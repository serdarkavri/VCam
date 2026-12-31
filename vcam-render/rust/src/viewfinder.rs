use crate::{demosaic_chroma_at, smoothstep, srgb_eotf, srgb_oetf};

const COARSE_CELLS: usize = 24;
const FINE_CELLS: usize = 64;
const SAMPLES: usize = 8;

const LEAST_SCALE: f64 = 0.75;
const MOST_SCALE: f64 = 1.40;
const SCALE_STEPS: usize = 15;
const MOST_SHIFT: isize = 5;

const LEAST_OVERLAP: f64 = 0.35;
const MIN_OVERLAP: usize = 30;
const LEAST_FINE_CORR: f64 = 0.64;
const LEAST_MARGIN: f64 = 0.04;
const SYMMETRY_FINE_CORR: f64 = 0.68;

const EDGE_STEP: f64 = 0.15;
const NEUTRAL_SPREAD: f64 = 0.09;
const GAIN_OUTLIER: f64 = 0.06;
const MATRIX_OUTLIER: f64 = 2.4;
const RIDGE: f64 = 0.10;
const MOST_LOG_GAIN: f64 = 0.46;
const MAX_MATRIX_CHANGE: f64 = 0.08;
const LEAST_CHANGE: f64 = 0.008;

const LUMA: [f32; 3] = [0.2126, 0.7152, 0.0722];
const LUMA64: [f64; 3] = [0.2126, 0.7152, 0.0722];

#[derive(Clone, Copy)]
pub struct ViewfinderRef<'a> {
    pub rgba: &'a [u8],
    pub width: usize,
    pub height: usize,
    /// True in PhotoFoto (match both spatial HDR tone and 3x3 linear color to viewfinder);
    /// False in Night mode (match WB/3x3 color to viewfinder when usable, but use standalone
    /// spatial HDR tone so dark night previews don't keep the photo dark).
    pub match_tone: bool,
}

pub struct SpatialToneGrid {
    pub gw: usize,
    pub gh: usize,
    pub lg_grid: Vec<f32>,
    pub log_y_raw: Vec<f32>,
}

impl SpatialToneGrid {
    #[inline]
    pub fn gain_at(&self, u: f32, v: f32, pixel_lin_y: f32) -> f32 {
        let fx = (u * self.gw as f32 - 0.5).clamp(0.0, (self.gw - 1) as f32);
        let fy = (v * self.gh as f32 - 0.5).clamp(0.0, (self.gh - 1) as f32);
        let cx = (fx + 0.5) as isize;
        let cy = (fy + 0.5) as isize;
        let pixel_log_y = pixel_lin_y.max(1e-5).ln();

        const INV_RANGE_SQ: f32 = 1.0 / (0.42 * 0.42);
        let mut sum_lg = 0.0f32;
        let mut sum_base = 0.0f32;
        let mut w_sum = 0.0f32;
        for dy in -1isize..=1 {
            let gy = cy + dy;
            if gy < 0 || gy >= self.gh as isize {
                continue;
            }
            let wy = (1.5 - (fy - gy as f32).abs()).max(0.0);
            if wy <= 0.0 {
                continue;
            }
            let row = gy as usize * self.gw;
            for dx in -1isize..=1 {
                let gx = cx + dx;
                if gx < 0 || gx >= self.gw as isize {
                    continue;
                }
                let wx = (1.5 - (fx - gx as f32).abs()).max(0.0);
                if wx <= 0.0 {
                    continue;
                }
                let idx = row + gx as usize;
                let base_ly = self.log_y_raw[idx];
                let d_log = pixel_log_y - base_ly;
                let t = d_log * d_log * INV_RANGE_SQ;
                let w_rng = 1.0 / ((1.0 + t) * (1.0 + t));
                let w = wx * wy * (w_rng + 1e-4);
                sum_lg += w * self.lg_grid[idx];
                sum_base += w * base_ly;
                w_sum += w;
            }
        }
        if w_sum <= 1e-9 {
            return 1.0;
        }
        let inv_w = 1.0 / w_sum;
        let lg_px = sum_lg * inv_w;
        let base_log_y_px = sum_base * inv_w;
        let detail = ((pixel_log_y - base_log_y_px) * 0.18).clamp(-0.24, 0.24);
        (lg_px + detail).exp()
    }
}

pub struct ViewfinderMatch {
    pub matrix: Option<[f32; 9]>,
    pub tone_grid: Option<SpatialToneGrid>,
    pub sat_scale: f32,
    pub report: String,
}

#[derive(Clone)]
struct Grid {
    across: usize,
    down: usize,
    rgb: Vec<[f32; 3]>,
    y: Vec<f32>,
    clip_frac: Vec<f32>,
    corr_log_y: Vec<f32>,
}

impl Grid {
    fn new(across: usize, down: usize) -> Self {
        let n = across * down;
        Self {
            across,
            down,
            rgb: vec![[0.0; 3]; n],
            y: vec![0.0; n],
            clip_frac: vec![0.0; n],
            corr_log_y: vec![f32::NAN; n],
        }
    }

    fn sample_corr(&self, fx: f64, fy: f64) -> f32 {
        let x0 = fx.floor() as isize;
        let y0 = fy.floor() as isize;
        if x0 < 0 || y0 < 0 || x0 + 1 >= self.across as isize || y0 + 1 >= self.down as isize {
            return f32::NAN;
        }
        let x0 = x0 as usize;
        let y0 = y0 as usize;
        let i00 = y0 * self.across + x0;
        let i01 = i00 + 1;
        let i10 = i00 + self.across;
        let i11 = i10 + 1;
        let l00 = self.corr_log_y[i00];
        let l01 = self.corr_log_y[i01];
        let l10 = self.corr_log_y[i10];
        let l11 = self.corr_log_y[i11];
        if l00.is_nan() || l01.is_nan() || l10.is_nan() || l11.is_nan() {
            return f32::NAN;
        }
        let ax = (fx - x0 as f64) as f32;
        let ay = (fy - y0 as f64) as f32;
        let w00 = (1.0 - ax) * (1.0 - ay);
        let w01 = ax * (1.0 - ay);
        let w10 = (1.0 - ax) * ay;
        let w11 = ax * ay;
        w00 * l00 + w01 * l01 + w10 * l10 + w11 * l11
    }

    fn sample_rgb_tone(&self, fx: f64, fy: f64) -> Option<([f32; 3], f32, f32)> {
        if fx < -0.5 || fy < -0.5 || fx > self.across as f64 - 0.5 || fy > self.down as f64 - 0.5 {
            return None;
        }
        let fx_c = fx.clamp(0.0, (self.across - 1) as f64);
        let fy_c = fy.clamp(0.0, (self.down - 1) as f64);
        let x0 = fx_c.floor() as usize;
        let y0 = fy_c.floor() as usize;
        let x1 = (x0 + 1).min(self.across - 1);
        let y1 = (y0 + 1).min(self.down - 1);
        let ax = (fx_c - x0 as f64) as f32;
        let ay = (fy_c - y0 as f64) as f32;
        let w00 = (1.0 - ax) * (1.0 - ay);
        let w01 = ax * (1.0 - ay);
        let w10 = (1.0 - ax) * ay;
        let w11 = ax * ay;
        let i00 = y0 * self.across + x0;
        let i01 = y0 * self.across + x1;
        let i10 = y1 * self.across + x0;
        let i11 = y1 * self.across + x1;
        let mut rgb = [0.0f32; 3];
        for c in 0..3 {
            rgb[c] = w00 * self.rgb[i00][c]
                + w01 * self.rgb[i01][c]
                + w10 * self.rgb[i10][c]
                + w11 * self.rgb[i11][c];
        }
        let y = w00 * self.y[i00] + w01 * self.y[i01] + w10 * self.y[i10] + w11 * self.y[i11];
        let clip = w00 * self.clip_frac[i00]
            + w01 * self.clip_frac[i01]
            + w10 * self.clip_frac[i10]
            + w11 * self.clip_frac[i11];
        Some((rgb, y, clip))
    }

    fn sample_pair_rgb(&self, fx: f64, fy: f64) -> Option<([f32; 3], f32, f32)> {
        let x0 = fx.floor() as isize;
        let y0 = fy.floor() as isize;
        if x0 < 0 || y0 < 0 || x0 + 1 >= self.across as isize || y0 + 1 >= self.down as isize {
            return None;
        }
        let x0 = x0 as usize;
        let y0 = y0 as usize;
        let idxs = [
            y0 * self.across + x0,
            y0 * self.across + x0 + 1,
            (y0 + 1) * self.across + x0,
            (y0 + 1) * self.across + x0 + 1,
        ];
        for &idx in &idxs {
            if self.clip_frac[idx] > 0.03 || self.y[idx] < 0.005 {
                return None;
            }
        }
        let ax = (fx - x0 as f64) as f32;
        let ay = (fy - y0 as f64) as f32;
        let w = [
            (1.0 - ax) * (1.0 - ay),
            ax * (1.0 - ay),
            (1.0 - ax) * ay,
            ax * ay,
        ];
        let mut rgb = [0.0f32; 3];
        let mut y = 0.0f32;
        let mut clip = 0.0f32;
        for (k, &idx) in idxs.iter().enumerate() {
            for c in 0..3 {
                rgb[c] += w[k] * self.rgb[idx][c];
            }
            y += w[k] * self.y[idx];
            clip += w[k] * self.clip_frac[idx];
        }
        Some((rgb, y, clip))
    }
}

fn grid_dims(width: usize, height: usize, cells: usize) -> (usize, usize) {
    if width >= height {
        let down = ((cells as f32 * height as f32 / width as f32).round() as usize).max(1);
        (cells, down)
    } else {
        let across = ((cells as f32 * width as f32 / height as f32).round() as usize).max(1);
        (across, cells)
    }
}

fn build_vf_grid(vf: ViewfinderRef<'_>, cells: usize, lut: &[f32; 256]) -> Grid {
    let (across, down) = grid_dims(vf.width, vf.height, cells);
    let mut grid = Grid::new(across, down);
    for cy in 0..down {
        let top = cy * vf.height / down;
        let bottom = ((cy + 1) * vf.height / down).max(top + 1).min(vf.height);
        let step_y = ((bottom - top) / SAMPLES).max(1);
        for cx in 0..across {
            let left = cx * vf.width / across;
            let right = ((cx + 1) * vf.width / across).max(left + 1).min(vf.width);
            let step_x = ((right - left) / SAMPLES).max(1);
            let mut r = 0.0f32;
            let mut g = 0.0f32;
            let mut b = 0.0f32;
            let mut samples = 0u32;
            let mut clipped = 0u32;
            let mut y = top + step_y / 2;
            if y >= bottom {
                y = top;
            }
            while y < bottom {
                let mut x = left + step_x / 2;
                if x >= right {
                    x = left;
                }
                while x < right {
                    let off = (y * vf.width + x) * 4;
                    let pr = vf.rgba[off];
                    let pg = vf.rgba[off + 1];
                    let pb = vf.rgba[off + 2];
                    if pr >= 250 || pg >= 250 || pb >= 250 {
                        clipped += 1;
                    }
                    r += lut[pr as usize];
                    g += lut[pg as usize];
                    b += lut[pb as usize];
                    samples += 1;
                    x += step_x;
                }
                y += step_y;
            }
            if samples == 0 {
                continue;
            }
            let inv = 1.0 / samples as f32;
            r *= inv;
            g *= inv;
            b *= inv;
            let luma = LUMA[0] * r + LUMA[1] * g + LUMA[2] * b;
            let clip_f = clipped as f32 * inv;
            let idx = cy * across + cx;
            grid.rgb[idx] = [r, g, b];
            grid.y[idx] = luma;
            grid.clip_frac[idx] = clip_f;
            if luma >= 0.003 && clip_f <= 0.35 {
                grid.corr_log_y[idx] = luma.ln();
            }
        }
    }
    grid
}

#[allow(clippy::too_many_arguments)]
fn build_raw_grid(
    bayer: &[f32],
    green: &[f32],
    width: usize,
    height: usize,
    cfa: i32,
    cam_to_display: &[f32; 9],
    cells: usize,
) -> (Grid, f32) {
    let (across, down) = grid_dims(width, height, cells);
    let mut grid = Grid::new(across, down);
    let m = cam_to_display;
    let mut all_y: Vec<f32> = Vec::with_capacity(across * down);

    for cy in 0..down {
        let top = cy * height / down;
        let bottom = ((cy + 1) * height / down).max(top + 1).min(height);
        let step_y = ((bottom - top) / SAMPLES).max(1);
        for cx in 0..across {
            let left = cx * width / across;
            let right = ((cx + 1) * width / across).max(left + 1).min(width);
            let step_x = ((right - left) / SAMPLES).max(1);
            let mut r = 0.0f32;
            let mut g = 0.0f32;
            let mut b = 0.0f32;
            let mut samples = 0u32;
            let mut clipped = 0u32;
            let mut y = top + step_y / 2;
            if y >= bottom {
                y = top;
            }
            while y < bottom {
                let mut x = left + step_x / 2;
                if x >= right {
                    x = left;
                }
                while x < right {
                    let ch = crate::cfa_channel(cfa, x, y);
                    let wb = demosaic_chroma_at(bayer, green, width, height, x, y, ch);
                    let dr = (m[0] * wb[0] + m[1] * wb[1] + m[2] * wb[2]).max(0.0);
                    let dg = (m[3] * wb[0] + m[4] * wb[1] + m[5] * wb[2]).max(0.0);
                    let db = (m[6] * wb[0] + m[7] * wb[1] + m[8] * wb[2]).max(0.0);
                    if dr.min(dg).min(db) > 0.96 {
                        clipped += 1;
                    }
                    r += dr;
                    g += dg;
                    b += db;
                    samples += 1;
                    x += step_x;
                }
                y += step_y;
            }
            if samples == 0 {
                continue;
            }
            let inv = 1.0 / samples as f32;
            r *= inv;
            g *= inv;
            b *= inv;
            let luma = LUMA[0] * r + LUMA[1] * g + LUMA[2] * b;
            let clip_f = clipped as f32 * inv;
            let idx = cy * across + cx;
            grid.rgb[idx] = [r, g, b];
            grid.y[idx] = luma;
            grid.clip_frac[idx] = clip_f;
            if luma > 0.0 {
                all_y.push(luma);
            }
        }
    }

    let median_y = if all_y.is_empty() {
        0.1
    } else {
        all_y.sort_by(|a, b| a.total_cmp(b));
        all_y[all_y.len() / 2]
    };
    let raw_dark_floor = (median_y * 0.02).clamp(0.00015, 0.003);
    for i in 0..(across * down) {
        if grid.y[i] >= raw_dark_floor && grid.clip_frac[i] <= 0.35 {
            grid.corr_log_y[i] = grid.y[i].ln();
        }
    }
    (grid, raw_dark_floor)
}

#[derive(Clone, Copy)]
struct Placement {
    turn: i32,
    mirror: bool,
    scale: f64,
    dx: f64,
    dy: f64,
}

impl Placement {
    fn moved(&self, scale_by: f64, x: f64, y: f64) -> Self {
        Self {
            turn: self.turn,
            mirror: self.mirror,
            scale: self.scale * scale_by,
            dx: self.dx + x,
            dy: self.dy + y,
        }
    }
}

#[derive(Clone, Copy)]
struct Fit {
    placement: Placement,
    correlation: f64,
}

impl Fit {
    fn score(&self) -> f64 {
        self.correlation
            - 0.012 * self.placement.scale.ln().abs()
            - 0.008 * self.placement.dx.hypot(self.placement.dy)
    }

    fn beats(&self, other: Option<Fit>) -> bool {
        if self.correlation.is_nan() {
            return false;
        }
        match other {
            None => true,
            Some(o) => o.correlation.is_nan() || self.score() > o.score(),
        }
    }
}

struct Frames {
    photo_w: f64,
    photo_h: f64,
    shown_w: f64,
    shown_h: f64,
}

impl Frames {
    fn place(&self, p: Placement, photo: &Grid, cx: usize, cy: usize, shown: &Grid) -> (f64, f64) {
        let mut u = (cx as f64 + 0.5) / photo.across as f64;
        let v = (cy as f64 + 0.5) / photo.down as f64;
        if p.mirror {
            u = 1.0 - u;
        }
        let (ru, rv, turned_w, turned_h) = match p.turn & 3 {
            0 => (u, v, self.photo_w, self.photo_h),
            1 => (1.0 - v, u, self.photo_h, self.photo_w),
            2 => (1.0 - u, 1.0 - v, self.photo_w, self.photo_h),
            _ => (v, 1.0 - u, self.photo_h, self.photo_w),
        };
        let size = ((self.shown_w * self.shown_h) / (turned_w * turned_h)).sqrt() * p.scale;
        let longer = self.shown_w.max(self.shown_h);
        let x = self.shown_w * 0.5 + p.dx * longer + (ru - 0.5) * turned_w * size;
        let y = self.shown_h * 0.5 + p.dy * longer + (rv - 0.5) * turned_h * size;
        (
            x / self.shown_w * shown.across as f64 - 0.5,
            y / self.shown_h * shown.down as f64 - 0.5,
        )
    }
}

fn expected_turn_mirror(rotation: i32, mirror: bool) -> (i32, bool) {
    let rot = ((rotation % 360) + 360) % 360;
    match (rot, mirror) {
        (90, false) => (1, false),
        (90, true) => (3, true),
        (180, false) => (2, false),
        (180, true) => (2, true),
        (270, false) => (3, false),
        (270, true) => (1, true),
        (_, true) => (0, true),
        _ => (0, false),
    }
}

fn correlation(p: Placement, frames: &Frames, photo: &Grid, shown: &Grid) -> f64 {
    let mut sa = 0.0f64;
    let mut sb = 0.0f64;
    let mut saa = 0.0f64;
    let mut sbb = 0.0f64;
    let mut sab = 0.0f64;
    let mut n = 0usize;
    let mut usable = 0usize;
    for cy in 0..photo.down {
        for cx in 0..photo.across {
            let a = photo.corr_log_y[cy * photo.across + cx];
            if a.is_nan() {
                continue;
            }
            usable += 1;
            let (fx, fy) = frames.place(p, photo, cx, cy, shown);
            let b = shown.sample_corr(fx, fy);
            if b.is_nan() {
                continue;
            }
            let ad = a as f64;
            let bd = b as f64;
            sa += ad;
            sb += bd;
            saa += ad * ad;
            sbb += bd * bd;
            sab += ad * bd;
            n += 1;
        }
    }
    if n < MIN_OVERLAP || (n as f64) < LEAST_OVERLAP * usable as f64 {
        return f64::NAN;
    }
    let nf = n as f64;
    let va = saa - sa * sa / nf;
    let vb = sbb - sb * sb / nf;
    let vab = sab - sa * sb / nf;
    if va <= 1e-9 || vb <= 1e-9 {
        return f64::NAN;
    }
    vab / (va * vb).sqrt()
}

fn search_turn(turn: i32, mirror: bool, frames: &Frames, photo: &Grid, shown: &Grid) -> Fit {
    let mut best = Fit {
        placement: Placement {
            turn,
            mirror,
            scale: 1.0,
            dx: 0.0,
            dy: 0.0,
        },
        correlation: f64::NAN,
    };
    for s in 0..SCALE_STEPS {
        let scale = LEAST_SCALE * (MOST_SCALE / LEAST_SCALE).powf(s as f64 / (SCALE_STEPS - 1) as f64);
        for iy in -MOST_SHIFT..=MOST_SHIFT {
            for ix in -MOST_SHIFT..=MOST_SHIFT {
                let p = Placement {
                    turn,
                    mirror,
                    scale,
                    dx: ix as f64 / COARSE_CELLS as f64,
                    dy: iy as f64 / COARSE_CELLS as f64,
                };
                let fit = Fit {
                    placement: p,
                    correlation: correlation(p, frames, photo, shown),
                };
                if fit.beats(Some(best)) {
                    best = fit;
                }
            }
        }
    }
    best
}

fn refine(
    around: Placement,
    scale_step: f64,
    scale_steps: isize,
    shift_step: f64,
    shift_steps: isize,
    frames: &Frames,
    photo: &Grid,
    shown: &Grid,
) -> Fit {
    let mut best = Fit {
        placement: around,
        correlation: f64::NAN,
    };
    for s in -scale_steps..=scale_steps {
        let scale_by = (s as f64 * scale_step).exp();
        for iy in -shift_steps..=shift_steps {
            for ix in -shift_steps..=shift_steps {
                let p = around.moved(scale_by, ix as f64 * shift_step, iy as f64 * shift_step);
                let fit = Fit {
                    placement: p,
                    correlation: correlation(p, frames, photo, shown),
                };
                if fit.beats(Some(best)) {
                    best = fit;
                }
            }
        }
    }
    best
}

struct Pairs {
    photo: Vec<[f64; 3]>,
    shown: Vec<[f64; 3]>,
    weight: Vec<f64>,
    neutral: Vec<f64>,
}

impl Pairs {
    fn error(&self, m: &[[f64; 3]; 3]) -> f64 {
        let mut sum = 0.0f64;
        let mut total = 0.0f64;
        for i in 0..self.photo.len() {
            let x = self.photo[i];
            let y = self.shown[i];
            let w = self.weight[i];
            for c in 0..3 {
                let d = m[c][0] * x[0] + m[c][1] * x[1] + m[c][2] * x[2] - y[c];
                sum += w * d * d;
            }
            total += w;
        }
        if total <= 1e-12 {
            return f64::INFINITY;
        }
        (sum / (3.0 * total)).sqrt()
    }
}

fn collect_pairs(
    p: Placement,
    frames: &Frames,
    photo: &Grid,
    shown: &Grid,
    raw_dark_floor: f32,
) -> Pairs {
    let mut pairs = Pairs {
        photo: Vec::new(),
        shown: Vec::new(),
        weight: Vec::new(),
        neutral: Vec::new(),
    };
    if photo.across < 3 || photo.down < 3 {
        return pairs;
    }

    struct Candidate {
        i: usize,
        prgb: [f32; 3],
        srgb: [f32; 3],
        py: f32,
        sy: f32,
        log_r: f64,
        log_v: f64,
    }
    let mut cands: Vec<Candidate> = Vec::new();
    for cy in 1..(photo.down - 1) {
        for cx in 1..(photo.across - 1) {
            let i = cy * photo.across + cx;
            if photo.clip_frac[i] > 0.03 || photo.y[i] < raw_dark_floor {
                continue;
            }
            let prgb = photo.rgb[i];
            if prgb[0] <= 1e-5 || prgb[1] <= 1e-5 || prgb[2] <= 1e-5 {
                continue;
            }
            let (fx, fy) = frames.place(p, photo, cx, cy, shown);
            let Some((srgb, sy, _)) = shown.sample_pair_rgb(fx, fy) else {
                continue;
            };
            if srgb[0] <= 1e-5 || srgb[1] <= 1e-5 || srgb[2] <= 1e-5 || sy <= 1e-5 {
                continue;
            }
            cands.push(Candidate {
                i,
                prgb,
                srgb,
                py: photo.y[i],
                sy,
                log_r: (photo.y[i] as f64).ln(),
                log_v: (sy as f64).ln(),
            });
        }
    }
    if cands.is_empty() {
        return pairs;
    }

    let n = cands.len() as f64;
    let mean_raw = cands.iter().map(|c| c.log_r).sum::<f64>() / n;
    let var_raw = cands
        .iter()
        .map(|c| (c.log_r - mean_raw) * (c.log_r - mean_raw))
        .sum::<f64>()
        / n;
    let std_raw = var_raw.sqrt().max(0.25);
    let mean_vf = cands.iter().map(|c| c.log_v).sum::<f64>() / n;
    let var_vf = cands
        .iter()
        .map(|c| (c.log_v - mean_vf) * (c.log_v - mean_vf))
        .sum::<f64>()
        / n;
    let std_vf = var_vf.sqrt().max(0.25);

    for cand in &cands {
        let z_raw = (cand.log_r - mean_raw) / std_raw;
        let z_vf = (cand.log_v - mean_vf) / std_vf;
        let dz = (z_raw - z_vf).abs();
        // Reject 3D parallax mismatches (e.g. warm foreground window bar over cool blue sky)
        if dz > 0.70 {
            continue;
        }
        let parallax_w = 1.0 / (1.0 + (dz / 0.35) * (dz / 0.35));

        let i = cand.i;
        let own = cand.py.ln();
        let mut step = 0.0f64;
        for j in [i - 1, i + 1, i - photo.across, i + photo.across] {
            let other = if photo.y[j] >= raw_dark_floor {
                (photo.y[j].ln() - own).abs() as f64
            } else {
                1.0
            };
            step = step.max(other);
        }
        let py = cand.py as f64;
        let syd = cand.sy as f64;
        let x = [
            cand.prgb[0] as f64 / py,
            cand.prgb[1] as f64 / py,
            cand.prgb[2] as f64 / py,
        ];
        let y = [
            cand.srgb[0] as f64 / syd,
            cand.srgb[1] as f64 / syd,
            cand.srgb[2] as f64 / syd,
        ];
        let mut spread = 0.0f64;
        for c in 0..3 {
            spread += (y[c] - 1.0) * (y[c] - 1.0);
        }
        spread = (spread / 3.0).sqrt() / NEUTRAL_SPREAD;
        pairs.photo.push(x);
        pairs.shown.push(y);
        pairs.weight.push(
            parallax_w / (1.0 + (step / EDGE_STEP) * (step / EDGE_STEP)),
        );
        pairs.neutral.push(1.0 / (1.0 + spread * spread));
    }
    pairs
}

fn fit_white_balance(pairs: &Pairs) -> [[f64; 3]; 3] {
    let mut du = 0.0f64;
    let mut dv = 0.0f64;
    for round in 0..6 {
        let mut su = 0.0f64;
        let mut sv = 0.0f64;
        let mut total = 0.0f64;
        for i in 0..pairs.photo.len() {
            let x = pairs.photo[i];
            let y = pairs.shown[i];
            let u = (y[0] / y[1]).ln() - (x[0] / x[1]).ln();
            let v = (y[2] / y[1]).ln() - (x[2] / x[1]).ln();
            let off = (u - du).hypot(v - dv) / GAIN_OUTLIER;
            let r_w = if round == 0 { 1.0 } else { 1.0 / (1.0 + off * off) };
            let w = pairs.weight[i] * pairs.neutral[i] * r_w;
            su += w * u;
            sv += w * v;
            total += w;
        }
        if total <= 1e-12 {
            break;
        }
        du = su / total;
        dv = sv / total;
    }
    let red = du.clamp(-MOST_LOG_GAIN, MOST_LOG_GAIN).exp();
    let blue = dv.clamp(-MOST_LOG_GAIN, MOST_LOG_GAIN).exp();
    let norm = LUMA64[0] * red + LUMA64[1] + LUMA64[2] * blue;
    [
        [red / norm, 0.0, 0.0],
        [0.0, 1.0 / norm, 0.0],
        [0.0, 0.0, blue / norm],
    ]
}

fn det3(
    a: f64, b: f64, c: f64,
    d: f64, e: f64, f: f64,
    g: f64, h: f64, i: f64,
) -> f64 {
    a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
}

fn solve3(a: &[[f64; 3]; 3], b: &[f64; 3]) -> Option<[f64; 3]> {
    let d = det3(
        a[0][0], a[0][1], a[0][2],
        a[1][0], a[1][1], a[1][2],
        a[2][0], a[2][1], a[2][2],
    );
    if d.abs() < 1e-12 {
        return None;
    }
    Some([
        det3(
            b[0], a[0][1], a[0][2],
            b[1], a[1][1], a[1][2],
            b[2], a[2][1], a[2][2],
        ) / d,
        det3(
            a[0][0], b[0], a[0][2],
            a[1][0], b[1], a[1][2],
            a[2][0], b[2], a[2][2],
        ) / d,
        det3(
            a[0][0], a[0][1], b[0],
            a[1][0], a[1][1], b[1],
            a[2][0], a[2][1], b[2],
        ) / d,
    ])
}

fn largest_change(m: &[[f64; 3]; 3], from: &[[f64; 3]; 3]) -> f64 {
    let mut best = 0.0f64;
    for c in 0..3 {
        for r in 0..3 {
            best = best.max((m[c][r] - from[c][r]).abs());
        }
    }
    best
}

fn fit_colour_matrix(pairs: &Pairs, gains: &[[f64; 3]; 3]) -> [[f64; 3]; 3] {
    let n = pairs.photo.len();
    let mut m = *gains;
    let mut robust = vec![1.0f64; n];
    let mut residual = vec![0.0f64; n];
    for _ in 0..5 {
        let mut a = [[0.0f64; 3]; 3];
        let mut b = [[0.0f64; 3]; 3];
        let mut total = 0.0f64;
        for i in 0..n {
            let x = pairs.photo[i];
            let y = pairs.shown[i];
            let w = pairs.weight[i] * (1.0 + pairs.neutral[i]) * robust[i];
            total += w;
            for r in 0..3 {
                for c in 0..3 {
                    a[r][c] += w * x[r] * x[c];
                    b[c][r] += w * x[r] * y[c];
                }
            }
        }
        let ridge = RIDGE * total;
        for r in 0..3 {
            a[r][r] += ridge;
        }
        for c in 0..3 {
            let rhs = [
                b[c][0] + ridge * gains[c][0],
                b[c][1] + ridge * gains[c][1],
                b[c][2] + ridge * gains[c][2],
            ];
            let Some(row) = solve3(&a, &rhs) else {
                return *gains;
            };
            m[c] = row;
        }
        for i in 0..n {
            let x = pairs.photo[i];
            let mut sum = 0.0f64;
            for c in 0..3 {
                let d = m[c][0] * x[0] + m[c][1] * x[1] + m[c][2] * x[2] - pairs.shown[i][c];
                sum += d * d;
            }
            residual[i] = sum.sqrt();
        }
        let mut sorted = residual.clone();
        sorted.sort_by(|x, y| x.total_cmp(y));
        let sigma = (0.01f64.max(1.4826 * sorted[n / 2])) * MATRIX_OUTLIER;
        for i in 0..n {
            let off = residual[i] / sigma;
            robust[i] = 1.0 / (1.0 + off * off);
        }
    }
    let mut grey = 0.0f64;
    for c in 0..3 {
        grey += LUMA64[c] * (m[c][0] + m[c][1] + m[c][2]);
    }
    if grey <= 1e-6 {
        return *gains;
    }
    for c in 0..3 {
        for r in 0..3 {
            m[c][r] /= grey;
        }
    }
    let change = largest_change(&m, gains);
    if change > MAX_MATRIX_CHANGE {
        let keep = MAX_MATRIX_CHANGE / change;
        for c in 0..3 {
            for r in 0..3 {
                m[c][r] = gains[c][r] + keep * (m[c][r] - gains[c][r]);
            }
        }
    }
    m
}

fn fit_sat_scale(pairs: &Pairs, matrix: Option<[f32; 9]>, blend: f32) -> f32 {
    let mut sum_log = 0.0f64;
    let mut w_sum = 0.0f64;
    for i in 0..pairs.photo.len() {
        let x = pairs.photo[i];
        let y = pairs.shown[i];
        let mx = if let Some(m) = matrix {
            let r = (m[0] as f64 * x[0] + m[1] as f64 * x[1] + m[2] as f64 * x[2]).max(0.0);
            let g = (m[3] as f64 * x[0] + m[4] as f64 * x[1] + m[5] as f64 * x[2]).max(0.0);
            let b = (m[6] as f64 * x[0] + m[7] as f64 * x[1] + m[8] as f64 * x[2]).max(0.0);
            let ly = (LUMA64[0] * r + LUMA64[1] * g + LUMA64[2] * b).max(1e-6);
            [r / ly, g / ly, b / ly]
        } else {
            x
        };
        // Evaluate chroma directly in sRGB midtone space (matching suppress_shadow_color_casts_srgb)
        let sr = [
            srgb_oetf((0.25 * mx[0]) as f32) as f64,
            srgb_oetf((0.25 * mx[1]) as f32) as f64,
            srgb_oetf((0.25 * mx[2]) as f32) as f64,
        ];
        let sv = [
            srgb_oetf((0.25 * y[0]) as f32) as f64,
            srgb_oetf((0.25 * y[1]) as f32) as f64,
            srgb_oetf((0.25 * y[2]) as f32) as f64,
        ];
        let yr = LUMA64[0] * sr[0] + LUMA64[1] * sr[1] + LUMA64[2] * sr[2];
        let yv = LUMA64[0] * sv[0] + LUMA64[1] * sv[1] + LUMA64[2] * sv[2];
        let dr = [sr[0] - yr, sr[1] - yr, sr[2] - yr];
        let dv = [sv[0] - yv, sv[1] - yv, sv[2] - yv];
        let cr = (dr[0] * dr[0] + dr[1] * dr[1] + dr[2] * dr[2]).sqrt();
        let cv = (dv[0] * dv[0] + dv[1] * dv[1] + dv[2] * dv[2]).sqrt();
        if cr < 0.08 || cv < 0.11 {
            continue;
        }
        let cos_sim = (dr[0] * dv[0] + dr[1] * dv[1] + dr[2] * dv[2]) / (cr * cv);
        if cos_sim < 0.78 {
            continue;
        }
        let ratio = (cv / cr).clamp(0.70, 1.55);
        // Cap chroma weight at mid-chroma so skin and foliage are not drowned out by vivid accents
        let w = pairs.weight[i] * cos_sim * cv.min(0.22);
        sum_log += w * ratio.ln();
        w_sum += w;
    }
    if w_sum <= 1e-4 {
        return 1.0;
    }
    let srgb_ratio = (sum_log / w_sum).exp().clamp(0.90, 1.38) as f32;
    1.0 + blend * (srgb_ratio - 1.0)
}

fn weighted_median(items: &mut [(f32, f32)]) -> Option<f32> {
    if items.is_empty() {
        return None;
    }
    items.sort_by(|a, b| a.0.total_cmp(&b.0));
    let total_w: f32 = items.iter().map(|(_, w)| *w).sum();
    if total_w <= 1e-6 {
        return None;
    }
    let half = total_w * 0.5;
    let mut acc = 0.0f32;
    for &(val, w) in items.iter() {
        acc += w;
        if acc >= half {
            return Some(val);
        }
    }
    Some(items[items.len() - 1].0)
}

fn build_spatial_tone_grid(
    p: Placement,
    frames: &Frames,
    raw_fine: &Grid,
    vf_fine: &Grid,
    colour_matrix: Option<[f32; 9]>,
    blend: f32,
) -> Option<(SpatialToneGrid, f32, f32)> {
    let gw = raw_fine.across;
    let gh = raw_fine.down;
    let n = gw * gh;

    let mut y_raw = vec![0.0f32; n];
    let mut log_y_raw = vec![0.0f32; n];
    for i in 0..n {
        let c = raw_fine.rgb[i];
        let (r, g, b) = if let Some(m) = colour_matrix {
            (
                (m[0] * c[0] + m[1] * c[1] + m[2] * c[2]).max(0.0),
                (m[3] * c[0] + m[4] * c[1] + m[5] * c[2]).max(0.0),
                (m[6] * c[0] + m[7] * c[1] + m[8] * c[2]).max(0.0),
            )
        } else {
            (c[0], c[1], c[2])
        };
        let y = (LUMA[0] * r + LUMA[1] * g + LUMA[2] * b).max(1e-5);
        y_raw[i] = y;
        log_y_raw[i] = y.ln();
    }

    let mut y_vf_opt = vec![None; n];
    let mut clip_vf = vec![0.0f32; n];
    let mut raw_ys: Vec<f32> = Vec::with_capacity(n);
    let mut vf_ys: Vec<f32> = Vec::with_capacity(n);
    let mut lg_0_sum = 0.0f32;
    let mut lg_0_wsum = 0.0f32;
    let mut clipped_raw_ys: Vec<f32> = Vec::new();

    for cy in 0..gh {
        for cx in 0..gw {
            let i = cy * gw + cx;
            let (fx, fy) = frames.place(p, raw_fine, cx, cy, vf_fine);
            let Some((_, y_vf, vf_clip)) = vf_fine.sample_rgb_tone(fx, fy) else {
                continue;
            };
            y_vf_opt[i] = Some(y_vf);
            clip_vf[i] = vf_clip;
            if y_raw[i] < 1e-4 {
                continue;
            }
            if vf_clip > 0.05 {
                clipped_raw_ys.push(y_raw[i]);
            }
            raw_ys.push(y_raw[i]);
            vf_ys.push(y_vf);
            let y_target_0 = if y_vf > 0.85 {
                0.85 + 0.14 * (y_vf - 0.85) / (0.16 + (y_vf - 0.85))
            } else {
                y_vf.max(1e-4)
            };
            let lg_0 = (y_target_0 / y_raw[i]).ln();
            let mid_w0 = 0.15 + 0.85 * smoothstep(0.004, 0.035, y_raw[i]);
            let w_0 = mid_w0 * if vf_clip > 0.35 { 0.25 } else { 1.0 };
            lg_0_sum += lg_0 * w_0;
            lg_0_wsum += w_0;
        }
    }

    let count = raw_ys.len();
    if count < MIN_OVERLAP {
        return None;
    }

    let lg_mean_0 = if lg_0_wsum > 1e-6 {
        (lg_0_sum / lg_0_wsum).clamp(-1.2, 2.2)
    } else {
        0.0
    };

    // Strip milky preview haze pedestal so dark interiors stay anchored instead of turning grey
    raw_ys.sort_by(|a, b| a.total_cmp(b));
    vf_ys.sort_by(|a, b| a.total_cmp(b));
    let p02_idx = ((count as f32 * 0.02) as usize).min(count - 1);
    let raw_p02 = raw_ys[p02_idx];
    let vf_p02 = vf_ys[p02_idx];
    let expected_vf_p02 = raw_p02 * lg_mean_0.exp();
    let vf_pedestal = if vf_p02 > 0.008 && vf_p02 < 0.055 && expected_vf_p02 < vf_p02 * 0.78 {
        ((vf_p02 - expected_vf_p02) * 0.82).clamp(0.0, 0.036)
    } else {
        0.0
    };

    let mut y_vf_clean = vec![0.0f32; n];
    let mut vf_log_grid = vec![0.0f32; n];
    let mut lg_samples: Vec<(f32, f32)> = Vec::with_capacity(count);
    let mut raw_logs: Vec<f32> = Vec::with_capacity(count);
    let mut vf_logs: Vec<f32> = Vec::with_capacity(count);

    for i in 0..n {
        let Some(y_vf) = y_vf_opt[i] else {
            continue;
        };
        let cleaned = (y_vf - vf_pedestal).max(y_vf * 0.28);
        y_vf_clean[i] = cleaned;
        let vf_l = cleaned.max(1e-4).ln();
        vf_log_grid[i] = vf_l;
        if y_raw[i] < 1e-4 {
            continue;
        }
        let y_target = if cleaned > 0.85 {
            0.85 + 0.14 * (cleaned - 0.85) / (0.16 + (cleaned - 0.85))
        } else {
            cleaned.max(1e-4)
        };
        let lg = (y_target / y_raw[i]).ln();
        let mid_w = 0.15 + 0.85 * smoothstep(0.004, 0.035, y_raw[i]);
        let w = mid_w * if clip_vf[i] > 0.35 { 0.25 } else { 1.0 };
        lg_samples.push((lg, w));
        raw_logs.push(log_y_raw[i]);
        vf_logs.push(vf_l);
    }

    let lg_wsum: f32 = lg_samples.iter().map(|(_, w)| *w).sum();
    let lg_mean = if lg_wsum > 1e-6 {
        (lg_samples.iter().map(|(v, w)| v * w).sum::<f32>() / lg_wsum).clamp(-1.2, 2.2)
    } else {
        0.0
    };
    let lg_global = weighted_median(&mut lg_samples)?.clamp(-1.2, 2.2);

    let mean_raw = raw_logs.iter().sum::<f32>() / count as f32;
    let var_raw = raw_logs.iter().map(|v| (v - mean_raw) * (v - mean_raw)).sum::<f32>() / count as f32;
    let std_raw = var_raw.sqrt().max(0.25);
    let mean_vf = vf_logs.iter().sum::<f32>() / count as f32;
    let var_vf = vf_logs.iter().map(|v| (v - mean_vf) * (v - mean_vf)).sum::<f32>() / count as f32;
    let std_vf = var_vf.sqrt().max(0.25);

    // Common highlight compression reference for VF-clipped cells so 16-bit RAW cloud texture survives
    let raw_clip_peak = if !clipped_raw_ys.is_empty() {
        clipped_raw_ys.sort_by(|a, b| a.total_cmp(b));
        let idx = ((clipped_raw_ys.len() as f32 * 0.95) as usize).min(clipped_raw_ys.len() - 1);
        Some(clipped_raw_ys[idx].max(1e-4))
    } else {
        None
    };

    let mut num_lg = vec![0.0f32; n];
    let mut den_conf = vec![0.0f32; n];
    let mut total_conf = 0.0f32;

    for gy in 0..gh {
        for gx in 0..gw {
            let i = gy * gw + gx;
            if y_vf_opt[i].is_none() || y_raw[i] < 1e-4 {
                continue;
            }
            let cleaned = y_vf_clean[i];
            let y_target = if cleaned > 0.85 {
                0.85 + 0.14 * (cleaned - 0.85) / (0.16 + (cleaned - 0.85))
            } else {
                cleaned.max(1e-4)
            };
            let lg_unclipped = (y_target / y_raw[i]).ln();
            let lg_raw = if let Some(peak) = raw_clip_peak {
                let clip_t = smoothstep(0.05, 0.45, clip_vf[i]);
                if clip_t > 0.0 {
                    let lg_clip = (0.88 / peak).ln();
                    lg_unclipped * (1.0 - clip_t) + lg_clip * clip_t
                } else {
                    lg_unclipped
                }
            } else {
                lg_unclipped
            };

            let vf_log_i = vf_log_grid[i];
            let z_raw = (log_y_raw[i] - mean_raw) / std_raw;
            let z_vf = (vf_log_i - mean_vf) / std_vf;
            let dz = (z_raw - z_vf).abs();

            // Reject moved/occluded objects (e.g. dark branch in RAW over bright VF sky)
            let mut conf = if clip_vf[i] > 0.35 && y_raw[i] > 0.55 {
                0.85
            } else if dz > 0.95 && (lg_raw - lg_global).abs() > 0.45 {
                0.0
            } else {
                let t = dz / 0.85;
                1.0 / (1.0 + t * t * t * t)
            };

            // Local 3x3 structural agreement curbs parallax halos and flattened macro seams
            if conf > 0.0 {
                let mut sum_nbr_raw = 0.0f32;
                let mut sum_nbr_vf = 0.0f32;
                let mut nbr_n = 0.0f32;
                for dy in -1isize..=1 {
                    let ny = gy as isize + dy;
                    if ny < 0 || ny >= gh as isize {
                        continue;
                    }
                    for dx in -1isize..=1 {
                        if dx == 0 && dy == 0 {
                            continue;
                        }
                        let nx = gx as isize + dx;
                        if nx < 0 || nx >= gw as isize {
                            continue;
                        }
                        let ni = ny as usize * gw + nx as usize;
                        if y_vf_opt[ni].is_some() && y_raw[ni] >= 1e-4 {
                            sum_nbr_raw += log_y_raw[ni];
                            sum_nbr_vf += vf_log_grid[ni];
                            nbr_n += 1.0;
                        }
                    }
                }
                if nbr_n > 0.0 {
                    let nbr_raw = sum_nbr_raw / nbr_n;
                    let nbr_vf = sum_nbr_vf / nbr_n;
                    let d_struct = ((log_y_raw[i] - nbr_raw) - (vf_log_i - nbr_vf)).abs();
                    let t_s = d_struct / 0.35;
                    conf *= 1.0 / (1.0 + t_s * t_s * t_s * t_s);
                }
            }

            let dark_taper = smoothstep(0.0003, 0.0025, y_raw[i]);
            let lg_max = lg_global + 1.95 * dark_taper;
            let lg_min = lg_global - 1.45;
            let lg_clamped = lg_raw.clamp(lg_min, lg_max);
            num_lg[i] = conf * lg_clamped;
            den_conf[i] = conf;
            total_conf += conf;
        }
    }

    if total_conf <= 1.0 {
        return None;
    }

    // 8 passes of RAW-guided joint-bilateral grid inpainting/smoothing
    const KERNEL: [f32; 9] = [1.0, 2.0, 1.0, 2.0, 4.0, 2.0, 1.0, 2.0, 1.0];
    const INV_2_SIGMA_SQ: f32 = 1.0 / (2.0 * 0.38 * 0.38);
    let mut next_num = vec![0.0f32; n];
    let mut next_den = vec![0.0f32; n];
    for _ in 0..8 {
        for gy in 0..gh {
            for gx in 0..gw {
                let ci = gy * gw + gx;
                let c_log = log_y_raw[ci];
                let mut s_num = 0.0f32;
                let mut s_den = 0.0f32;
                for dy in -1isize..=1 {
                    let ny = (gy as isize + dy).clamp(0, (gh - 1) as isize) as usize;
                    for dx in -1isize..=1 {
                        let nx = (gx as isize + dx).clamp(0, (gw - 1) as isize) as usize;
                        let ni = ny * gw + nx;
                        let nd = den_conf[ni];
                        if nd <= 1e-6 {
                            continue;
                        }
                        let d = log_y_raw[ni] - c_log;
                        let spatial = KERNEL[((dy + 1) * 3 + (dx + 1)) as usize];
                        let w = spatial * (-(d * d) * INV_2_SIGMA_SQ).exp();
                        s_num += w * num_lg[ni];
                        s_den += w * nd;
                    }
                }
                if s_den > 1e-6 {
                    next_num[ci] = s_num / s_den * (den_conf[ci].max(0.05));
                    next_den[ci] = den_conf[ci].max(0.05);
                } else {
                    next_num[ci] = 0.0;
                    next_den[ci] = 0.0;
                }
            }
        }
        std::mem::swap(&mut num_lg, &mut next_num);
        std::mem::swap(&mut den_conf, &mut next_den);
    }

    let mut lg_grid = vec![lg_mean; n];
    let mut min_lg = f32::INFINITY;
    let mut max_lg = f32::NEG_INFINITY;
    for i in 0..n {
        let lg = if den_conf[i] > 1e-4 {
            (num_lg[i] / den_conf[i]).clamp(lg_global - 1.45, lg_global + 1.95)
        } else {
            lg_mean
        };
        let delta = (lg - lg_mean).clamp(-1.10, 1.25);
        // Never undo highlight protection on bright skies while still damping midtone HDR flattening
        let damp = if delta < 0.0 && y_raw[i] > 0.45 {
            0.96
        } else {
            0.74
        };
        let damped = lg_mean + damp * delta;
        let final_lg = lg_mean + blend * (damped - lg_mean);
        lg_grid[i] = final_lg;
        min_lg = min_lg.min(final_lg);
        max_lg = max_lg.max(final_lg);
    }

    Some((
        SpatialToneGrid {
            gw,
            gh,
            lg_grid,
            log_y_raw,
        },
        min_lg,
        max_lg,
    ))
}

#[allow(clippy::too_many_arguments)]
pub fn fit_viewfinder(
    bayer: &[f32],
    green: &[f32],
    width: usize,
    height: usize,
    cfa: i32,
    rotation: i32,
    mirror: bool,
    cam_to_display: &[f32; 9],
    vf: ViewfinderRef<'_>,
) -> Option<ViewfinderMatch> {
    let needed = vf.width.checked_mul(vf.height)?.checked_mul(4)?;
    if vf.width < 8 || vf.height < 8 || vf.rgba.len() < needed {
        return None;
    }

    let mut eotf_lut = [0.0f32; 256];
    for (i, slot) in eotf_lut.iter_mut().enumerate() {
        *slot = srgb_eotf(i as f32 / 255.0);
    }

    let vf_coarse = build_vf_grid(vf, COARSE_CELLS, &eotf_lut);
    let (raw_coarse, _) = build_raw_grid(bayer, green, width, height, cfa, cam_to_display, COARSE_CELLS);
    let frames = Frames {
        photo_w: width as f64,
        photo_h: height as f64,
        shown_w: vf.width as f64,
        shown_h: vf.height as f64,
    };

    let mut by_turn = Vec::with_capacity(8);
    let mut best_coarse: Option<Fit> = None;
    for o in 0..8 {
        let turn = o & 3;
        let m = o >= 4;
        let fit = search_turn(turn, m, &frames, &raw_coarse, &vf_coarse);
        if fit.beats(best_coarse) {
            best_coarse = Some(fit);
        }
        by_turn.push(fit);
    }
    let coarse = best_coarse?;
    if coarse.correlation.is_nan() {
        return None;
    }
    let mut second_turn = -1.0f64;
    for fit in &by_turn {
        if (fit.placement.turn != coarse.placement.turn || fit.placement.mirror != coarse.placement.mirror)
            && !fit.correlation.is_nan()
        {
            second_turn = second_turn.max(fit.correlation);
        }
    }

    let vf_fine = build_vf_grid(vf, FINE_CELLS, &eotf_lut);
    let (raw_fine, raw_dark_floor) = build_raw_grid(bayer, green, width, height, cfa, cam_to_display, FINE_CELLS);

    let (chosen_coarse, used_symmetry) = if coarse.correlation - second_turn >= LEAST_MARGIN {
        (coarse, false)
    } else {
        let (exp_turn, exp_mirror) = expected_turn_mirror(rotation, mirror);
        let exp_fit = by_turn
            .iter()
            .copied()
            .find(|f| f.placement.turn == exp_turn && f.placement.mirror == exp_mirror)?;
        if exp_fit.correlation.is_nan() {
            return None;
        }
        (exp_fit, true)
    };

    let mut fine = refine(
        chosen_coarse.placement,
        0.01,
        2,
        1.0 / (2.0 * FINE_CELLS as f64),
        4,
        &frames,
        &raw_fine,
        &vf_fine,
    );
    fine = refine(
        fine.placement,
        0.005,
        1,
        1.0 / (4.0 * FINE_CELLS as f64),
        1,
        &frames,
        &raw_fine,
        &vf_fine,
    );

    let min_corr = if used_symmetry {
        SYMMETRY_FINE_CORR
    } else {
        LEAST_FINE_CORR
    };
    if fine.correlation.is_nan() || fine.correlation < min_corr {
        return None;
    }

    let blend = smoothstep(0.60, 0.75, fine.correlation as f32);
    let p = fine.placement;
    let pairs = collect_pairs(p, &frames, &raw_fine, &vf_fine, raw_dark_floor);
    let mut matrix_opt: Option<[f32; 9]> = None;
    let mut mat_desc = String::from("no colour fit");
    if pairs.photo.len() >= 30 {
        let identity = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];
        let gains = fit_white_balance(&pairs);
        let err_before = pairs.error(&identity);
        let err_gains = pairs.error(&gains);
        let (chosen, err_after, kind) = if pairs.photo.len() >= 80 {
            let mat = fit_colour_matrix(&pairs, &gains);
            let err_mat = pairs.error(&mat);
            if err_mat <= err_gains {
                (mat, err_mat, "3x3")
            } else {
                (gains, err_gains, "wb")
            }
        } else {
            (gains, err_gains, "wb")
        };
        if err_after < err_before && largest_change(&chosen, &identity) >= LEAST_CHANGE {
            let bf = blend as f64;
            matrix_opt = Some([
                (1.0 + bf * (chosen[0][0] - 1.0)) as f32,
                (bf * chosen[0][1]) as f32,
                (bf * chosen[0][2]) as f32,
                (bf * chosen[1][0]) as f32,
                (1.0 + bf * (chosen[1][1] - 1.0)) as f32,
                (bf * chosen[1][2]) as f32,
                (bf * chosen[2][0]) as f32,
                (bf * chosen[2][1]) as f32,
                (1.0 + bf * (chosen[2][2] - 1.0)) as f32,
            ]);
            mat_desc = format!("{kind} ({}p err {err_before:.3}->{err_after:.3})", pairs.photo.len());
        } else {
            mat_desc = format!("kept ({}p)", pairs.photo.len());
        }
    }

    let sat_scale = fit_sat_scale(&pairs, matrix_opt, blend);

    let (tone_grid, tone_desc) = if vf.match_tone {
        if let Some((grid, min_lg, max_lg)) =
            build_spatial_tone_grid(p, &frames, &raw_fine, &vf_fine, matrix_opt, blend)
        {
            let min_ev = min_lg * std::f32::consts::LOG2_E;
            let max_ev = max_lg * std::f32::consts::LOG2_E;
            (Some(grid), format!("EV {min_ev:+.2}..{max_ev:+.2}"))
        } else {
            (None, String::from("tone fallback"))
        }
    } else {
        (None, String::from("colour only"))
    };

    let mode_tag = if tone_grid.is_some() {
        "VF tone+colour"
    } else if matrix_opt.is_some() {
        "VF colour"
    } else {
        return None;
    };

    let blend_desc = if blend < 0.99 {
        format!(" b={blend:.2}")
    } else {
        String::new()
    };
    let sat_desc = if (sat_scale - 1.0).abs() >= 0.02 {
        format!(" sat={sat_scale:.2}")
    } else {
        String::new()
    };
    let report = format!(
        "{mode_tag} turn {}{} scale {:.2} corr {:.3}{blend_desc}{sat_desc} {mat_desc} {tone_desc}",
        p.turn * 90,
        if p.mirror { "M" } else { "" },
        p.scale,
        fine.correlation,
    );

    Some(ViewfinderMatch {
        matrix: matrix_opt,
        tone_grid,
        sat_scale,
        report,
    })
}
