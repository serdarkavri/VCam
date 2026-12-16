use std::os::raw::c_char;
use std::slice;

const VERSION_CSTR: &[u8] = b"0.4.0\0";

/// Convert an IEEE-754 binary16 (FP16) bit pattern to f32, clamping NaN/negative values to 0.0.
#[inline]
pub fn f16_to_f32(bits: u16) -> f32 {
    let sign = (bits >> 15) & 1;
    let exp = ((bits >> 10) & 0x1f) as i32;
    let mant = (bits & 0x03ff) as u32;

    if sign != 0 {
        return 0.0;
    }
    if exp == 0 {
        if mant == 0 {
            return 0.0;
        }
        return (mant as f32) * (1.0 / 16_777_216.0);
    }
    if exp == 31 {
        return if mant == 0 { 65504.0 } else { 0.0 };
    }
    let f32_exp = ((exp - 15 + 127) as u32) << 23;
    let f32_mant = mant << 13;
    f32::from_bits(f32_exp | f32_mant)
}

/// CFA channel at (x, y): 0 = R, 1 = Gr, 2 = Gb, 3 = B.
#[inline]
fn cfa_channel(cfa: i32, x: usize, y: usize) -> usize {
    let odd_x = x & 1;
    let odd_y = y & 1;
    match cfa {
        0 => match (odd_y, odd_x) {
            (0, 0) => 0,
            (0, 1) => 1,
            (1, 0) => 2,
            _ => 3,
        },
        1 => match (odd_y, odd_x) {
            (0, 0) => 1,
            (0, 1) => 0,
            (1, 0) => 3,
            _ => 2,
        },
        2 => match (odd_y, odd_x) {
            (0, 0) => 2,
            (0, 1) => 3,
            (1, 0) => 0,
            _ => 1,
        },
        _ => match (odd_y, odd_x) {
            (0, 0) => 3,
            (0, 1) => 2,
            (1, 0) => 1,
            _ => 0,
        },
    }
}

/// Bilinearly sample the 4-channel lens-shading gain map (R, Gr, Gb, B) at normalized (u, v).
#[inline]
fn sample_gain(gain_map: &[f32], map_w: usize, map_h: usize, u: f32, v: f32, ch: usize) -> f32 {
    if map_w <= 1 && map_h <= 1 {
        return gain_map.get(ch).copied().unwrap_or(1.0);
    }
    let fx = (u * (map_w - 1) as f32).clamp(0.0, (map_w - 1) as f32);
    let fy = (v * (map_h - 1) as f32).clamp(0.0, (map_h - 1) as f32);
    let x0 = fx as usize;
    let y0 = fy as usize;
    let x1 = (x0 + 1).min(map_w - 1);
    let y1 = (y0 + 1).min(map_h - 1);
    let tx = fx - x0 as f32;
    let ty = fy - y0 as f32;

    let g00 = gain_map[(y0 * map_w + x0) * 4 + ch];
    let g10 = gain_map[(y0 * map_w + x1) * 4 + ch];
    let g01 = gain_map[(y1 * map_w + x0) * 4 + ch];
    let g11 = gain_map[(y1 * map_w + x1) * 4 + ch];

    let top = g00 + (g10 - g00) * tx;
    let bot = g01 + (g11 - g01) * tx;
    top + (bot - top) * ty
}

#[inline]
fn mul3x3(a: &[f32; 9], b: &[f32; 9]) -> [f32; 9] {
    let mut out = [0.0f32; 9];
    for r in 0..3 {
        for c in 0..3 {
            out[r * 3 + c] = a[r * 3] * b[c]
                + a[r * 3 + 1] * b[3 + c]
                + a[r * 3 + 2] * b[6 + c];
        }
    }
    out
}

#[inline]
fn srgb_oetf(x: f32) -> f32 {
    let v = x.clamp(0.0, 1.0);
    if v <= 0.0031308 {
        v * 12.92
    } else {
        1.055 * v.powf(1.0 / 2.4) - 0.055
    }
}

/// Safe clamped pixel lookup on a scalar plane.
#[inline]
fn at(buf: &[f32], w: usize, h: usize, x: isize, y: isize) -> f32 {
    let cx = x.clamp(0, (w - 1) as isize) as usize;
    let cy = y.clamp(0, (h - 1) as isize) as usize;
    buf[cy * w + cx]
}

/// Pass 1 of Hamilton-Adams directional Bayer demosaic:
/// Reconstructs full-resolution Green plane using horizontal vs. vertical Laplacian + gradient
/// steering so fine fences, branches, and hair have minimal zippering and moire.
fn demosaic_green_directional(bayer: &[f32], w: usize, h: usize, cfa: i32) -> Vec<f32> {
    let mut green = vec![0.0f32; w * h];
    for y in 0..h {
        let iy = y as isize;
        let row = y * w;
        for x in 0..w {
            let ch = cfa_channel(cfa, x, y);
            if ch == 1 || ch == 2 {
                green[row + x] = bayer[row + x];
                continue;
            }
            let ix = x as isize;
            let c = bayer[row + x];
            let n1 = at(bayer, w, h, ix, iy - 1);
            let s1 = at(bayer, w, h, ix, iy + 1);
            let w1 = at(bayer, w, h, ix - 1, iy);
            let e1 = at(bayer, w, h, ix + 1, iy);

            let n2 = at(bayer, w, h, ix, iy - 2);
            let s2 = at(bayer, w, h, ix, iy + 2);
            let w2 = at(bayer, w, h, ix - 2, iy);
            let e2 = at(bayer, w, h, ix + 2, iy);

            let dh = (w1 - e1).abs() + (2.0 * c - w2 - e2).abs();
            let dv = (n1 - s1).abs() + (2.0 * c - n2 - s2).abs();

            let gh = 0.5 * (w1 + e1) + 0.25 * (2.0 * c - w2 - e2);
            let gv = 0.5 * (n1 + s1) + 0.25 * (2.0 * c - n2 - s2);

            let g = if dh + 1e-5 < dv * 0.92 {
                gh
            } else if dv + 1e-5 < dh * 0.92 {
                gv
            } else {
                0.5 * (gh + gv)
            };
            green[row + x] = g.max(0.0);
        }
    }
    green
}

/// Pass 2 of Hamilton-Adams directional demosaic:
/// Interpolates R and B via color-difference (R - G, B - G) bilinear/cross-interpolation on top
/// of the directional Green plane.
#[inline]
fn demosaic_chroma_at(
    bayer: &[f32],
    green: &[f32],
    w: usize,
    h: usize,
    x: usize,
    y: usize,
    ch: usize,
) -> [f32; 3] {
    let ix = x as isize;
    let iy = y as isize;
    let g = green[y * w + x];

    // Helper: color difference (bayer - green) at (dx, dy)
    let diff = |dx: isize, dy: isize| -> f32 {
        at(bayer, w, h, ix + dx, iy + dy) - at(green, w, h, ix + dx, iy + dy)
    };

    match ch {
        // Red site: R is known, B is at 4 diagonal neighbors
        0 => {
            let r = bayer[y * w + x];
            let bd = 0.25 * (diff(-1, -1) + diff(1, -1) + diff(-1, 1) + diff(1, 1));
            [r.max(0.0), g, (g + bd).max(0.0)]
        }
        // Gr site (Green on Red row): R is horizontal (-1,0)/(+1,0), B is vertical (0,-1)/(0,+1)
        1 => {
            let rd = 0.5 * (diff(-1, 0) + diff(1, 0));
            let bd = 0.5 * (diff(0, -1) + diff(0, 1));
            [(g + rd).max(0.0), g, (g + bd).max(0.0)]
        }
        // Gb site (Green on Blue row): B is horizontal, R is vertical
        2 => {
            let rd = 0.5 * (diff(0, -1) + diff(0, 1));
            let bd = 0.5 * (diff(-1, 0) + diff(1, 0));
            [(g + rd).max(0.0), g, (g + bd).max(0.0)]
        }
        // Blue site: B is known, R is at 4 diagonal neighbors
        _ => {
            let b = bayer[y * w + x];
            let rd = 0.25 * (diff(-1, -1) + diff(1, -1) + diff(-1, 1) + diff(1, 1));
            [(g + rd).max(0.0), g, b.max(0.0)]
        }
    }
}

/// Highlight shoulder: 1:1 linear below `KNEE`, smooth roll-off above it that reaches 1.0 exactly
/// at `white`, the brightest level of the scene (1.0 = no compression). Applied on max(R, G, B) so
/// saturated colors keep their hue.
#[inline]
fn highlight_shoulder(v: f32, white: f32) -> f32 {
    const KNEE: f32 = 0.46;
    if v <= KNEE {
        return v;
    }
    let head = 1.0 - KNEE;
    let x = (v - KNEE) / head;
    let xw = ((white - KNEE) / head).max(1.0);
    (KNEE + head * x * (1.0 + x / (xw * xw)) / (1.0 + x)).min(1.0)
}

#[inline]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// Tone curve in sRGB space: 0 stays 0 and 1 stays 1, an S-curve keeps blacks deep, and a lift
/// centered on the upper midtones gives skin and walls the light a phone camera gives them.
fn natural_tone_srgb(x: f32) -> f32 {
    let v = x.clamp(0.0, 1.0);
    let s = v * v * (3.0 - 2.0 * v);
    let mids = 0.30 * v * v * (1.0 - v);
    let shadows = 0.03 * v * (1.0 - v) * (1.0 - v);
    (v + 0.20 * (s - v) + mids + shadows).clamp(0.0, 1.0)
}

/// Apply tone curve mostly on luminance (75% luma-preserving + 25% per-channel) so contrast
/// deepens blacks and 3D shading without exaggerating pinkish-red skin chroma.
#[inline]
fn apply_tone_luma_preserving(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
    let pr = natural_tone_srgb(r);
    let pg = natural_tone_srgb(g);
    let pb = natural_tone_srgb(b);

    let y = 0.299 * r + 0.587 * g + 0.114 * b;
    if y <= 1e-5 {
        return (pr, pg, pb);
    }
    let ty = natural_tone_srgb(y);
    let scale = ty / y;
    let lr = (r * scale).clamp(0.0, 1.0);
    let lg = (g * scale).clamp(0.0, 1.0);
    let lb = (b * scale).clamp(0.0, 1.0);

    (
        (0.20 * lr + 0.80 * pr).clamp(0.0, 1.0),
        (0.20 * lg + 0.80 * pg).clamp(0.0, 1.0),
        (0.20 * lb + 0.80 * pb).clamp(0.0, 1.0),
    )
}

/// Gentle portrait skin-hue harmony in sRGB:
/// Nudges pinkish-red skin tones (+5.5 deg) toward warm golden-peach and softly calms excess
/// cheek/nose redness (-10% sat) while leaving vivid safety orange (sat > 0.58) and neutrals untouched.
#[inline]
fn skin_harmony_srgb(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
    let max_c = r.max(g).max(b);
    let min_c = r.min(g).min(b);
    let delta = max_c - min_c;
    if delta < 0.02 || max_c < 0.18 || max_c > 0.96 || r < max_c {
        return (r, g, b);
    }
    let sat = delta / max_c;
    if sat < 0.07 || sat > 0.58 {
        return (r, g, b);
    }
    let h_deg = 60.0 * ((g - b) / delta); // -60..+60 in R-dominant sector
    if h_deg < -22.0 || h_deg > 24.0 {
        return (r, g, b);
    }

    let w_h = smoothstep(-22.0, -5.0, h_deg) * (1.0 - smoothstep(14.0, 24.0, h_deg));
    let w_s = smoothstep(0.07, 0.14, sat) * (1.0 - smoothstep(0.42, 0.58, sat));
    let w_l = smoothstep(0.20, 0.32, max_c) * (1.0 - smoothstep(0.86, 0.96, max_c));
    let w = w_h * w_s * w_l;
    if w <= 1e-4 {
        return (r, g, b);
    }

    let new_h = h_deg + 3.2 * w;
    let new_sat = (sat * (1.0 + 0.08 * w)).min(0.58);
    let new_delta = new_sat * max_c;
    let nr = max_c;
    let (ng, nb) = if new_h >= 0.0 {
        let b_val = max_c - new_delta;
        let g_val = b_val + new_delta * (new_h / 60.0);
        (g_val, b_val)
    } else {
        let g_val = max_c - new_delta;
        let b_val = g_val + new_delta * (-new_h / 60.0);
        (g_val, b_val)
    };
    (nr.clamp(0.0, 1.0), ng.clamp(0.0, 1.0), nb.clamp(0.0, 1.0))
}

/// Backlit-aware exposure gain (1.0 ..= MAX_GAIN), held back by the 94th percentile:
/// Blends 38th and 55th percentiles so bright skies don't starve foreground faces/shadows of gain.
fn estimate_exposure_gain(bayer: &[f32], width: usize, height: usize, cfa: i32) -> f32 {
    const MAX_GAIN: f32 = 1.9;
    const HIGHLIGHT_TARGET: f32 = 1.0;
    let mut hist = [0u32; 256];
    let mut total = 0u64;
    let step_y = (height / 256).max(2) & !1;
    let step_x = (width / 256).max(2) & !1;

    let mut y = 0usize;
    while y < height {
        let mut x = 0usize;
        while x < width {
            let ch = cfa_channel(cfa, x, y);
            let gx = if ch == 1 || ch == 2 {
                bayer[y * width + x]
            } else if x + 1 < width {
                bayer[y * width + x + 1]
            } else {
                bayer[y * width + x]
            };
            let s = srgb_oetf(gx.clamp(0.0, 1.0));
            let bin = ((s * 255.0) as usize).min(255);
            hist[bin] += 1;
            total += 1;
            x += step_x;
        }
        y += step_y;
    }

    if total == 0 {
        return 1.0;
    }

    let c38 = (total * 38) / 100;
    let c55 = (total * 55) / 100;
    let c94 = (total * 94) / 100;
    let mut acc = 0u64;
    let mut b38 = 96usize;
    let mut b55 = 128usize;
    let mut b94 = 220usize;
    let mut got38 = false;
    let mut got55 = false;
    for (i, &c) in hist.iter().enumerate() {
        acc += c as u64;
        if !got38 && acc >= c38 {
            b38 = i;
            got38 = true;
        }
        if !got55 && acc >= c55 {
            b55 = i;
            got55 = true;
        }
        if acc >= c94 {
            b94 = i;
            break;
        }
    }

    let s38 = (b38 as f32 + 0.5) / 255.0;
    let s55 = (b55 as f32 + 0.5) / 255.0;
    let s94 = (b94 as f32 + 0.5) / 255.0;
    let lin94 = s94.powf(2.2);
    let hl_cap = (HIGHLIGHT_TARGET / lin94.max(0.05)).clamp(1.0, MAX_GAIN);

    let blended_srgb = 0.45 * s38 + 0.55 * s55;
    if blended_srgb < 0.04 {
        return hl_cap;
    }
    let blended_lin = blended_srgb.powf(2.2);
    const TARGET_LIN: f32 = 0.29;
    (TARGET_LIN / blended_lin).clamp(1.0, hl_cap)
}

/// The level that becomes white (1.0 ..= 2.2): the 99.5th percentile of the brightest channel after
/// `gain`, in display space. A scene without strong highlights keeps its whites white, not grey.
fn estimate_white(
    bayer: &[f32],
    green: &[f32],
    width: usize,
    height: usize,
    cfa: i32,
    cam_to_display: &[f32; 9],
    gain: f32,
) -> f32 {
    const BINS: usize = 512;
    const MAX_WHITE: f32 = 2.2;
    let mut hist = [0u32; BINS];
    let mut total = 0u32;
    // Odd steps visit all four CFA sites
    let step_y = (height / 256).max(1) | 1;
    let step_x = (width / 256).max(1) | 1;
    for y in (0..height).step_by(step_y) {
        for x in (0..width).step_by(step_x) {
            let ch = cfa_channel(cfa, x, y);
            let c = demosaic_chroma_at(bayer, green, width, height, x, y, ch);
            let m = cam_to_display;
            let r = m[0] * c[0] + m[1] * c[1] + m[2] * c[2];
            let g = m[3] * c[0] + m[4] * c[1] + m[5] * c[2];
            let b = m[6] * c[0] + m[7] * c[1] + m[8] * c[2];
            let peak = (r.max(g).max(b) * gain / MAX_WHITE).clamp(0.0, 1.0);
            hist[((peak * BINS as f32) as usize).min(BINS - 1)] += 1;
            total += 1;
        }
    }
    let above = total / 200;
    let mut acc = 0u32;
    for i in (0..BINS).rev() {
        acc += hist[i];
        if acc > above {
            return ((i + 1) as f32 / BINS as f32 * MAX_WHITE).clamp(1.0, MAX_WHITE);
        }
    }
    1.0
}

/// Shadow luma above this is never denoised.
const SHADOW_DN_END: f32 = 0.24;

/// Luma noise (sRGB, 0..1) of the dark parts of the photo, one value per `BLOCK` px block.
struct ShadowNoise {
    cols: usize,
    rows: usize,
    sigma: Vec<f32>,
}

impl ShadowNoise {
    const BLOCK: usize = 32;

    /// Immerkaer's Laplacian estimate at stride 2 (demosaiced grain spans several pixels).
    /// Texture reads as noise, so every block takes the lowest value around it, capped by the
    /// photo's own quiet dark blocks. None when there are no dark blocks or they are clean.
    fn measure(luma: &[f32], w: usize, h: usize) -> Option<ShadowNoise> {
        const B: usize = ShadowNoise::BLOCK;
        let cols = w / B;
        let rows = h / B;
        if cols == 0 || rows == 0 {
            return None;
        }
        let mut raw = vec![-1.0f32; cols * rows];
        let mut dark: Vec<f32> = Vec::new();
        for r in 0..rows {
            for c in 0..cols {
                let (mut sum, mut level, mut n) = (0.0f32, 0.0f32, 0.0f32);
                for y in (r * B + 2)..(r * B + B - 2) {
                    let up = (y - 2) * w;
                    let mid = y * w;
                    let down = (y + 2) * w;
                    for x in (c * B + 2)..(c * B + B - 2) {
                        let v = luma[up + x - 2] + luma[up + x + 2] + luma[down + x - 2]
                            + luma[down + x + 2]
                            + 4.0 * luma[mid + x]
                            - 2.0 * (luma[up + x] + luma[down + x] + luma[mid + x - 2]
                                + luma[mid + x + 2]);
                        sum += v.abs();
                        level += luma[mid + x];
                        n += 1.0;
                    }
                }
                level /= n;
                // Clipped black hides its noise, brighter blocks are not ours
                if level > 0.02 && level < SHADOW_DN_END {
                    let s = sum / n * (1.253_314_1 / 6.0);
                    raw[r * cols + c] = s;
                    dark.push(s);
                }
            }
        }
        if dark.is_empty() {
            return None;
        }
        dark.sort_by(|a, b| a.total_cmp(b));
        let quiet = dark[dark.len() / 4];
        if quiet < 0.0008 {
            return None;
        }
        let cap = (quiet * 4.0).min(0.03);
        let mut sigma = vec![quiet; cols * rows];
        for r in 0..rows {
            for c in 0..cols {
                let mut low = f32::MAX;
                for nr in r.saturating_sub(1)..=(r + 1).min(rows - 1) {
                    for nc in c.saturating_sub(1)..=(c + 1).min(cols - 1) {
                        let s = raw[nr * cols + nc];
                        if s >= 0.0 {
                            low = low.min(s);
                        }
                    }
                }
                if low < f32::MAX {
                    sigma[r * cols + c] = low.min(cap);
                }
            }
        }
        Some(ShadowNoise { cols, rows, sigma })
    }

    /// Bilinear between block centers, so blocks leave no seams.
    #[inline]
    fn at(&self, x: usize, y: usize) -> f32 {
        let b = ShadowNoise::BLOCK as f32;
        let fx = ((x as f32 + 0.5) / b - 0.5).clamp(0.0, (self.cols - 1) as f32);
        let fy = ((y as f32 + 0.5) / b - 0.5).clamp(0.0, (self.rows - 1) as f32);
        let x0 = fx as usize;
        let y0 = fy as usize;
        let x1 = (x0 + 1).min(self.cols - 1);
        let y1 = (y0 + 1).min(self.rows - 1);
        let tx = fx - x0 as f32;
        let ty = fy - y0 as f32;
        let s = |cx: usize, cy: usize| self.sigma[cy * self.cols + cx];
        let top = s(x0, y0) + (s(x1, y0) - s(x0, y0)) * tx;
        let bot = s(x0, y1) + (s(x1, y1) - s(x0, y1)) * tx;
        top + (bot - top) * ty
    }
}

/// Mean of the 5x5 stride-2 neighbors that differ from `c` by less than 4 sigma (the difference of
/// two noisy pixels has 1.4 sigma itself): grain averages out, while fabric folds and edges
/// stronger than the noise stay.
#[inline]
fn denoise_shadow_luma(
    luma: &[f32],
    w: usize,
    h: usize,
    x: usize,
    y: usize,
    c: f32,
    sigma: f32,
) -> f32 {
    let inv = 1.0 / (16.0 * sigma * sigma).max(1e-12);
    let mut sum = 0.0f32;
    let mut weights = 0.0f32;
    for dy in [-4isize, -2, 0, 2, 4] {
        for dx in [-4isize, -2, 0, 2, 4] {
            let v = at(luma, w, h, x as isize + dx, y as isize + dy);
            let d = v - c;
            let k = (1.0 - d * d * inv).max(0.0);
            let k = k * k;
            sum += v * k;
            weights += k;
        }
    }
    sum / weights
}

/// Core 16-bit FP16 Bayer RAW -> minimal natural RGBA_8888 renderer (v0.3.0).
///
/// Pipeline:
/// 1. FP16 -> f32 + lens-shading gain map + white-balance normalization
/// 2. Backlit-aware exposure gain (1.0..=1.9x) and scene white point
/// 3. Hamilton-Adams 2-pass directional Bayer demosaic (clean fine edges, minimal moire)
/// 4. Camera RGB -> ProPhoto -> sRGB via exact 3x3 color matrices
/// 5. Clipped highlight white recovery + hue-preserving peak-channel shoulder
/// 6. Zero-anchored backlit-friendly tone curve + shadow-aware luma micro-sharpening
/// 7. Shadow-only chroma smoothing and noise-adaptive luma denoise
#[allow(clippy::too_many_arguments)]
pub fn render_fp16_bayer(
    raw_f16: &[u16],
    width: usize,
    height: usize,
    cfa: i32,
    rotation: i32,
    mirror: bool,
    white_point: [f32; 3],
    gain_map: Option<(&[f32], usize, usize)>,
    sensor_to_prophoto: [f32; 9],
    display_matrix: [f32; 9],
    out_rgba: &mut [u8],
) -> Result<(usize, usize), i32> {
    if width < 4 || height < 4 {
        return Err(-1);
    }
    let pixel_count = width.checked_mul(height).ok_or(-2)?;
    if raw_f16.len() < pixel_count || out_rgba.len() < pixel_count * 4 {
        return Err(-3);
    }

    let wp = [
        if white_point[0] > 1e-4 { white_point[0] } else { 1.0 },
        if white_point[1] > 1e-4 { white_point[1] } else { 1.0 },
        if white_point[2] > 1e-4 { white_point[2] } else { 1.0 },
    ];
    let inv_wp = [1.0 / wp[0], 1.0 / wp[1], 1.0 / wp[2]];
    let ccm = mul3x3(&display_matrix, &sensor_to_prophoto);

    let mut bayer = vec![0.0f32; pixel_count];
    let inv_w = 1.0 / (width - 1).max(1) as f32;
    let inv_h = 1.0 / (height - 1).max(1) as f32;

    for y in 0..height {
        let v = y as f32 * inv_h;
        let row = y * width;
        for x in 0..width {
            let idx = row + x;
            let ch = cfa_channel(cfa, x, y);
            let mut val = f16_to_f32(raw_f16[idx]);
            if let Some((gm, mw, mh)) = gain_map {
                let u = x as f32 * inv_w;
                val *= sample_gain(gm, mw, mh, u, v, ch);
            }
            let rgb_ch = match ch {
                0 => 0,
                1 | 2 => 1,
                _ => 2,
            };
            bayer[idx] = val * inv_wp[rgb_ch];
        }
    }

    let gain = estimate_exposure_gain(&bayer, width, height, cfa);
    let green = demosaic_green_directional(&bayer, width, height, cfa);

    let cam_to_display = [
        ccm[0] * wp[0], ccm[1] * wp[1], ccm[2] * wp[2],
        ccm[3] * wp[0], ccm[4] * wp[1], ccm[5] * wp[2],
        ccm[6] * wp[0], ccm[7] * wp[1], ccm[8] * wp[2],
    ];
    let white = estimate_white(&bayer, &green, width, height, cfa, &cam_to_display, gain);

    let mut srgb_buf = vec![0.0f32; pixel_count * 3];
    let mut luma_buf = vec![0.0f32; pixel_count];

    const SAT_BOOST: f32 = 1.15;

    for y in 0..height {
        for x in 0..width {
            let ch = cfa_channel(cfa, x, y);
            let wb_rgb = demosaic_chroma_at(&bayer, &green, width, height, x, y, ch);

            let wb_max = wb_rgb[0].max(wb_rgb[1]).max(wb_rgb[2]);
            let wb_min = wb_rgb[0].min(wb_rgb[1]).min(wb_rgb[2]);

            let cr = wb_rgb[0] * wp[0] * gain;
            let cg = wb_rgb[1] * wp[1] * gain;
            let cb = wb_rgb[2] * wp[2] * gain;

            let mut r = (ccm[0] * cr + ccm[1] * cg + ccm[2] * cb).max(0.0);
            let mut g = (ccm[3] * cr + ccm[4] * cg + ccm[5] * cb).max(0.0);
            let mut b = (ccm[6] * cr + ccm[7] * cg + ccm[8] * cb).max(0.0);

            let lin_luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
            // Sensor level, before the gain: a brighter exposure must not bleach unclipped colors
            let sensor_luma = lin_luma / gain;
            if sensor_luma > 1.35 || (wb_min > 0.88 && wb_max > 1.05) {
                let luma_desat = ((sensor_luma - 1.35) / 0.85).clamp(0.0, 1.0);
                let clip_desat = if wb_min > 0.88 && wb_max > 1.05 {
                    ((wb_min - 0.88) / 0.25).clamp(0.0, 1.0)
                } else {
                    0.0
                };
                let t = luma_desat.max(clip_desat);
                let w = lin_luma;
                r += (w - r) * t;
                g += (w - g) * t;
                b += (w - b) * t;
            }

            let max_c = r.max(g).max(b);
            if max_c > 0.46 {
                let mapped = highlight_shoulder(max_c, white);
                let scale = mapped / max_c;
                r *= scale;
                g *= scale;
                b *= scale;
            }

            // Subtle linear black-point trim to remove faint shadow haze without crushing detail
            const BLACK_TRIM: f32 = 0.0015;
            let er = srgb_oetf((r - BLACK_TRIM).max(0.0));
            let eg = srgb_oetf((g - BLACK_TRIM).max(0.0));
            let eb = srgb_oetf((b - BLACK_TRIM).max(0.0));

            let (mut sr, mut sg, mut sb) = apply_tone_luma_preserving(er, eg, eb);
            let (hr, hg, hb) = skin_harmony_srgb(sr, sg, sb);
            sr = hr;
            sg = hg;
            sb = hb;

            let y_srgb = 0.299 * sr + 0.587 * sg + 0.114 * sb;
            // Suppress deep-shadow sensor chroma & purple/magenta corner cast (R > G && B > G)
            if y_srgb < 0.22 && sr > sg && sb > sg {
                let w_purp = (1.0 - smoothstep(0.05, 0.22, y_srgb)) * 0.72;
                let excess = sr.min(sb) - sg;
                sr = (sr - excess * w_purp).max(0.0);
                sb = (sb - excess * w_purp).max(0.0);
            }
            let y_adj = 0.299 * sr + 0.587 * sg + 0.114 * sb;
            let shadow_chroma = smoothstep(0.015, 0.14, y_adj).max(0.32);
            let eff_sat = shadow_chroma * (1.0 + (SAT_BOOST - 1.0) * smoothstep(0.05, 0.22, y_adj));
            sr = (y_adj + (sr - y_adj) * eff_sat).clamp(0.0, 1.0);
            sg = (y_adj + (sg - y_adj) * eff_sat).clamp(0.0, 1.0);
            sb = (y_adj + (sb - y_adj) * eff_sat).clamp(0.0, 1.0);

            let idx = y * width + x;
            srgb_buf[idx * 3] = sr;
            srgb_buf[idx * 3 + 1] = sg;
            srgb_buf[idx * 3 + 2] = sb;
            luma_buf[idx] = 0.299 * sr + 0.587 * sg + 0.114 * sb;
        }
    }

    let rot = ((rotation % 360) + 360) % 360;
    let (out_w, out_h) = if rot == 90 || rot == 270 {
        (height, width)
    } else {
        (width, height)
    };

    const SHARP_AMOUNT: f32 = 0.36;
    const NOISE_GATE: f32 = 0.012;
    const MAX_DELTA: f32 = 0.055;
    const SHADOW_DN_STRENGTH: f32 = 0.85;
    let shadow_noise = ShadowNoise::measure(&luma_buf, width, height);

    for y in 0..height {
        let ym1 = y.saturating_sub(1);
        let yp1 = (y + 1).min(height - 1);
        for x in 0..width {
            let xm1 = x.saturating_sub(1);
            let xp1 = (x + 1).min(width - 1);

            let idx = y * width + x;
            let c = luma_buf[idx];

            let blur = (4.0 * c
                + 2.0 * (luma_buf[ym1 * width + x]
                    + luma_buf[yp1 * width + x]
                    + luma_buf[y * width + xm1]
                    + luma_buf[y * width + xp1])
                + (luma_buf[ym1 * width + xm1]
                    + luma_buf[ym1 * width + xp1]
                    + luma_buf[yp1 * width + xm1]
                    + luma_buf[yp1 * width + xp1]))
                * (1.0 / 16.0);

            let diff = c - blur;
            let abs_diff = diff.abs();
            // Attenuate sharpening in deep shadows (c < 0.25) so noise doesn't get amplified
            let shadow_atten = ((c - 0.08) / 0.22).clamp(0.35, 1.0);
            let mut delta = if abs_diff > NOISE_GATE {
                let gated = diff.signum() * (abs_diff - NOISE_GATE);
                (gated * SHARP_AMOUNT * shadow_atten).clamp(-MAX_DELTA, MAX_DELTA)
            } else {
                0.0
            };

            // Lens-shading gain lifts luma grain in dark corners; clean it and don't sharpen it
            if c < SHADOW_DN_END {
                if let Some(noise) = &shadow_noise {
                    let w_dn = (1.0 - smoothstep(0.12, SHADOW_DN_END, c)) * SHADOW_DN_STRENGTH;
                    let clean =
                        denoise_shadow_luma(&luma_buf, width, height, x, y, c, noise.at(x, y));
                    delta = delta * (1.0 - w_dn) + (clean - c) * w_dn;
                }
            }

            let mut r_f = srgb_buf[idx * 3];
            let mut g_f = srgb_buf[idx * 3 + 1];
            let mut b_f = srgb_buf[idx * 3 + 2];

            // Shadow-only 5x5 stride-2 chroma smoothing (clears wider low-light blotches, preserves luma)
            if c < 0.22 {
                let w_cnr = (1.0 - smoothstep(0.04, 0.22, c)) * 0.75;
                let ym2 = y.saturating_sub(2);
                let yp2 = (y + 2).min(height - 1);
                let xm2 = x.saturating_sub(2);
                let xp2 = (x + 2).min(width - 1);
                let mut ar = 0.0f32;
                let mut ag = 0.0f32;
                let mut ab = 0.0f32;
                for sy in [ym2, y, yp2] {
                    let row_off = sy * width;
                    for sx in [xm2, x, xp2] {
                        let sidx = (row_off + sx) * 3;
                        ar += srgb_buf[sidx];
                        ag += srgb_buf[sidx + 1];
                        ab += srgb_buf[sidx + 2];
                    }
                }
                ar *= 1.0 / 9.0;
                ag *= 1.0 / 9.0;
                ab *= 1.0 / 9.0;
                let ay = 0.299 * ar + 0.587 * ag + 0.114 * ab;
                let cr = (c + (ar - ay)).clamp(0.0, 1.0);
                let cg = (c + (ag - ay)).clamp(0.0, 1.0);
                let cb = (c + (ab - ay)).clamp(0.0, 1.0);
                r_f += (cr - r_f) * w_cnr;
                g_f += (cg - g_f) * w_cnr;
                b_f += (cb - b_f) * w_cnr;
            }

            let sr = ((r_f + delta).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            let sg = ((g_f + delta).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            let sb = ((b_f + delta).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;

            let (mut dx, dy) = match rot {
                90 => (height - 1 - y, x),
                180 => (width - 1 - x, height - 1 - y),
                270 => (y, width - 1 - x),
                _ => (x, y),
            };
            if mirror {
                dx = out_w - 1 - dx;
            }

            let out_idx = (dy * out_w + dx) * 4;
            out_rgba[out_idx] = sr;
            out_rgba[out_idx + 1] = sg;
            out_rgba[out_idx + 2] = sb;
            out_rgba[out_idx + 3] = 255;
        }
    }

    Ok((out_w, out_h))
}

#[no_mangle]
pub extern "C" fn vcam_render_version() -> *const c_char {
    VERSION_CSTR.as_ptr() as *const c_char
}

#[no_mangle]
pub unsafe extern "C" fn vcam_render_fp16_bayer(
    raw_f16: *const u16,
    width: i32,
    height: i32,
    cfa: i32,
    rotation: i32,
    mirror: i32,
    white_point: *const f32,
    gain_map: *const f32,
    map_w: i32,
    map_h: i32,
    sensor_to_prophoto: *const f32,
    display_matrix: *const f32,
    out_rgba: *mut u8,
) -> i32 {
    if raw_f16.is_null()
        || white_point.is_null()
        || sensor_to_prophoto.is_null()
        || display_matrix.is_null()
        || out_rgba.is_null()
        || width < 4
        || height < 4
    {
        return -1;
    }

    let w = width as usize;
    let h = height as usize;
    let count = match w.checked_mul(h) {
        Some(n) => n,
        None => return -2,
    };

    let raw_slice = slice::from_raw_parts(raw_f16, count);
    let out_slice = slice::from_raw_parts_mut(out_rgba, count * 4);

    let wp_slice = slice::from_raw_parts(white_point, 3);
    let wp = [wp_slice[0], wp_slice[1], wp_slice[2]];

    let s2p_slice = slice::from_raw_parts(sensor_to_prophoto, 9);
    let mut s2p = [0.0f32; 9];
    s2p.copy_from_slice(s2p_slice);

    let dm_slice = slice::from_raw_parts(display_matrix, 9);
    let mut dm = [0.0f32; 9];
    dm.copy_from_slice(dm_slice);

    let gm = if !gain_map.is_null() && map_w > 0 && map_h > 0 {
        let gm_len = (map_w as usize) * (map_h as usize) * 4;
        Some((slice::from_raw_parts(gain_map, gm_len), map_w as usize, map_h as usize))
    } else {
        None
    };

    match render_fp16_bayer(
        raw_slice,
        w,
        h,
        cfa,
        rotation,
        mirror != 0,
        wp,
        gm,
        s2p,
        dm,
        out_slice,
    ) {
        Ok(_) => 0,
        Err(code) => code,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn f32_to_f16_simple(v: f32) -> u16 {
        if v <= 0.0 {
            return 0;
        }
        let bits = v.to_bits();
        let exp = ((bits >> 23) & 0xff) as i32 - 127 + 15;
        let mant = (bits >> 13) & 0x03ff;
        if exp <= 0 {
            return 0;
        }
        if exp >= 31 {
            return 0x7bff;
        }
        ((exp as u16) << 10) | (mant as u16)
    }

    #[test]
    fn fp16_conversion_basics() {
        assert_eq!(f16_to_f32(0x0000), 0.0);
        assert!((f16_to_f32(0x3c00) - 1.0).abs() < 1e-6);
        assert!((f16_to_f32(0x3800) - 0.5).abs() < 1e-6);
        assert_eq!(f16_to_f32(0xbc00), 0.0);
        assert_eq!(f16_to_f32(0x7e00), 0.0);
    }

    #[test]
    fn natural_tone_preserves_zero_black() {
        assert_eq!(natural_tone_srgb(0.0), 0.0);
        assert!((natural_tone_srgb(1.0) - 1.0).abs() < 1e-6);
        assert!(natural_tone_srgb(0.5) > 0.49 && natural_tone_srgb(0.5) < 0.55);
    }

    #[test]
    fn shoulder_reaches_white_and_never_turns_back() {
        for white in [1.0f32, 1.3, 2.2] {
            assert!((highlight_shoulder(white, white) - 1.0).abs() < 1e-5);
            let mut last = 0.0;
            for i in 0..=300 {
                let v = highlight_shoulder(i as f32 * 0.01, white);
                assert!(v >= last && v <= 1.0, "white {white}, step {i}");
                last = v;
            }
        }
        // Nothing above white 1.0: no compression at all
        assert!((highlight_shoulder(0.8, 1.0) - 0.8).abs() < 1e-5);
    }

    #[test]
    fn bright_wall_is_white_not_grey() {
        // Mostly mid-grey with a bright wall, unclipped: the wall must come out near white
        let (w, h) = (64usize, 64usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| f32_to_f16_simple(if i % w < 48 { 0.16 } else { 0.57 }))
            .collect();
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, &mut out)
            .unwrap();
        let wall = out[(32 * w + 56) * 4];
        assert!(wall > 235, "wall was {wall}");
    }

    #[test]
    fn uniform_gray_stays_neutral_all_cfas() {
        let w = 8usize;
        let h = 8usize;
        let raw = vec![f32_to_f16_simple(0.12); w * h];
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let wp = [1.0, 1.0, 1.0];
        let mut out = vec![0u8; w * h * 4];

        for cfa in 0..4 {
            let res = render_fp16_bayer(
                &raw, w, h, cfa, 0, false, wp, None, identity, identity, &mut out,
            );
            assert_eq!(res, Ok((w, h)));
            let idx = (4 * w + 4) * 4;
            assert_eq!(out[idx], out[idx + 1]);
            assert_eq!(out[idx + 1], out[idx + 2]);
            assert_eq!(out[idx + 3], 255);
            assert!(out[idx] > 100 && out[idx] < 165, "gray was {}", out[idx]);
        }
    }

    /// Flat `level` with Gaussian-like grain of `sd`, from a fixed-seed generator.
    fn grainy(w: usize, h: usize, sd: f32, level: impl Fn(usize) -> f32) -> Vec<f32> {
        let mut seed = 0x2545_f491u32;
        let mut uniform = || {
            seed ^= seed << 13;
            seed ^= seed >> 17;
            seed ^= seed << 5;
            seed as f32 / u32::MAX as f32
        };
        (0..w * h)
            .map(|i| {
                let g: f32 = (0..12).map(|_| uniform()).sum::<f32>() - 6.0;
                level(i % w) + sd * g
            })
            .collect()
    }

    fn mean_sd(v: &[f32]) -> (f32, f32) {
        let m = v.iter().sum::<f32>() / v.len() as f32;
        let var = v.iter().map(|x| (x - m) * (x - m)).sum::<f32>() / v.len() as f32;
        (m, var.sqrt())
    }

    #[test]
    fn shadow_denoise_cleans_grain_and_keeps_edges() {
        let (w, h) = (128usize, 128usize);
        let luma = grainy(w, h, 0.008, |x| if x < 64 { 0.06 } else { 0.12 });
        let noise = ShadowNoise::measure(&luma, w, h).expect("dark grain must be measured");
        let clean: Vec<f32> = (0..w * h)
            .map(|i| denoise_shadow_luma(&luma, w, h, i % w, i / w, luma[i], noise.at(i % w, i / w)))
            .collect();
        let column = |v: &[f32], a: usize, b: usize| -> Vec<f32> {
            (0..h).flat_map(|y| v[y * w + a..y * w + b].to_vec()).collect()
        };
        let (_, before) = mean_sd(&column(&luma, 8, 56));
        let (_, after) = mean_sd(&column(&clean, 8, 56));
        assert!(after < before * 0.5, "grain {before} -> {after}");
        let (left, _) = mean_sd(&column(&clean, 62, 64));
        let (right, _) = mean_sd(&column(&clean, 64, 66));
        assert!(right - left > 0.055, "edge kept only {}", right - left);
    }

    #[test]
    fn shadow_denoise_skips_clean_and_bright_photos() {
        let (w, h) = (96usize, 96usize);
        assert!(ShadowNoise::measure(&vec![0.1; w * h], w, h).is_none());
        assert!(ShadowNoise::measure(&grainy(w, h, 0.01, |_| 0.5), w, h).is_none());
    }

    #[test]
    fn rotation_and_mirror_dimensions() {
        let w = 8usize;
        let h = 6usize;
        let raw = vec![f32_to_f16_simple(0.2); w * h];
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];

        assert_eq!(
            render_fp16_bayer(&raw, w, h, 0, 90, false, [1.0; 3], None, identity, identity, &mut out),
            Ok((h, w))
        );
        assert_eq!(
            render_fp16_bayer(&raw, w, h, 0, 270, true, [1.0; 3], None, identity, identity, &mut out),
            Ok((h, w))
        );
    }

    #[test]
    fn ffi_rejects_null_pointers() {
        unsafe {
            let code = vcam_render_fp16_bayer(
                std::ptr::null(),
                8,
                8,
                0,
                0,
                0,
                std::ptr::null(),
                std::ptr::null(),
                0,
                0,
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null_mut(),
            );
            assert_eq!(code, -1);
        }
    }
}
