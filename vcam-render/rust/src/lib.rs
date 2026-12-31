use std::os::raw::c_char;
use std::slice;

mod viewfinder;
pub use viewfinder::ViewfinderRef;

const VERSION_CSTR: &[u8] = b"0.6.2\0";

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

#[inline]
fn srgb_eotf(x: f32) -> f32 {
    let v = x.clamp(0.0, 1.0);
    if v <= 0.04045 {
        v / 12.92
    } else {
        ((v + 0.055) / 1.055).powf(2.4)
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
fn highlight_shoulder_knee(v: f32, white: f32, knee: f32) -> f32 {
    if v <= knee {
        return v;
    }
    let head = 1.0 - knee;
    let x = (v - knee) / head;
    let xw = ((white - knee) / head).max(1.0);
    (knee + head * x * (1.0 + x / (xw * xw)) / (1.0 + x)).min(1.0)
}

#[inline]
fn highlight_shoulder(v: f32, white: f32) -> f32 {
    highlight_shoulder_knee(v, white, 0.62)
}

#[inline]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// Tone curve in sRGB space: 0 stays 0 and 1 stays 1, an S-curve keeps blacks deep, and a moderate
/// lift centered on the upper midtones gives skin and walls natural light without blowing highlights.
fn natural_tone_srgb(x: f32) -> f32 {
    let v = x.clamp(0.0, 1.0);
    let s = v * v * (3.0 - 2.0 * v);
    let mids = 0.18 * v * v * (1.0 - v);
    (v + 0.22 * (s - v) + mids).clamp(0.0, 1.0)
}

/// Apply tone curve mostly on luminance (75% luma-preserving + 25% per-channel) with smooth
/// hue-preserving highlight roll-off toward target luminance so sunlit skin never clips red.
#[inline]
fn apply_tone_luma_preserving(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
    let pr = natural_tone_srgb(r);
    let pg = natural_tone_srgb(g);
    let pb = natural_tone_srgb(b);

    let y = 0.2126 * r + 0.7152 * g + 0.0722 * b;
    if y <= 1e-5 {
        return (pr, pg, pb);
    }
    let ty = natural_tone_srgb(y);
    let scale = ty / y;
    let (mut sr0, mut sg0, mut sb0) = (r * scale, g * scale, b * scale);
    let peak = sr0.max(sg0).max(sb0);
    if peak > 1.0 && peak > ty + 1e-5 {
        let keep = ((1.0 - ty) / (peak - ty)).clamp(0.0, 1.0);
        sr0 = ty + (sr0 - ty) * keep;
        sg0 = ty + (sg0 - ty) * keep;
        sb0 = ty + (sb0 - ty) * keep;
    }
    let lr = sr0.clamp(0.0, 1.0);
    let lg = sg0.clamp(0.0, 1.0);
    let lb = sb0.clamp(0.0, 1.0);

    (
        (0.75 * lr + 0.25 * pr).clamp(0.0, 1.0),
        (0.75 * lg + 0.25 * pg).clamp(0.0, 1.0),
        (0.75 * lb + 0.25 * pb).clamp(0.0, 1.0),
    )
}

/// Gentle portrait skin-hue harmony in sRGB:
/// Pulls pinkish/magenta skin tones (h_deg < 16 deg) toward natural warm peach without shifting
/// already-warm skin orange, and softly calms excess cheek/nose redness (stronger in highlights)
/// while leaving vivid safety orange (sat > 0.56) and neutrals untouched.
#[inline]
fn skin_harmony_srgb(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
    let max_c = r.max(g).max(b);
    let min_c = r.min(g).min(b);
    let delta = max_c - min_c;
    if delta < 0.02 || max_c < 0.16 || max_c > 0.98 || r < max_c {
        return (r, g, b);
    }
    let sat = delta / max_c;
    if sat < 0.06 || sat > 0.56 {
        return (r, g, b);
    }
    let h_deg = 60.0 * ((g - b) / delta); // -60..+60 in R-dominant sector
    if h_deg < -52.0 || h_deg > 22.0 {
        return (r, g, b);
    }

    let w_h = smoothstep(-52.0, -28.0, h_deg) * (1.0 - smoothstep(14.0, 22.0, h_deg));
    let w_s = smoothstep(0.06, 0.13, sat) * (1.0 - smoothstep(0.42, 0.56, sat));
    let w_l = smoothstep(0.18, 0.28, max_c) * (1.0 - smoothstep(0.90, 0.98, max_c));
    let w_neg_sat = if h_deg < -18.0 {
        1.0 - smoothstep(0.28, 0.42, sat)
    } else {
        1.0
    };
    let w = w_h * w_s * w_l * w_neg_sat;
    if w <= 1e-4 {
        return (r, g, b);
    }

    let hue_pull = (16.0 - h_deg).max(0.0) * 0.55 * w;
    let new_h = h_deg + hue_pull;
    let hl_calm = 0.14 * smoothstep(0.68, 0.92, max_c);
    let new_sat = (sat * (1.0 - (0.08 + hl_calm) * w)).min(0.56);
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

/// Gently pulls LSC corner magenta skin fringe (R >= G, R >= B, B > G) back past neutral hue
/// and calms saturation by 10%, leaving warm (G >= B) skin tones completely untouched.
#[inline]
fn calm_magenta_fringe_srgb(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
    if r < g || r < b || b <= g {
        return (r, g, b);
    }
    let max_c = r;
    let delta = max_c - g;
    if delta < 0.015 || max_c < 0.14 || max_c > 0.96 {
        return (r, g, b);
    }
    let sat = delta / max_c;
    if sat < 0.05 || sat > 0.54 {
        return (r, g, b);
    }
    let h_deg = 60.0 * ((g - b) / delta); // strictly in [-60, 0)
    if h_deg < -52.0 {
        return (r, g, b);
    }
    let w_h = smoothstep(-52.0, -30.0, h_deg) * (1.0 - smoothstep(-4.0, 0.0, h_deg));
    let w_s = smoothstep(0.05, 0.11, sat) * (1.0 - smoothstep(0.42, 0.54, sat));
    let w_l = smoothstep(0.14, 0.24, max_c) * (1.0 - smoothstep(0.88, 0.96, max_c));
    let w = w_h * w_s * w_l;
    if w <= 1e-4 {
        return (r, g, b);
    }
    let new_h = h_deg + (3.0 - h_deg) * w;
    let new_sat = sat * (1.0 - 0.10 * w);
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

/// Suppresses deep-shadow purple/magenta (R > G && B > G) and cold blue cloth cast (B > G)
/// and tapers chroma in near-black shadows while optionally applying midtone saturation boost.
#[inline]
fn suppress_shadow_color_casts_srgb(
    mut sr: f32,
    mut sg: f32,
    mut sb: f32,
    sat_target: f32,
    vf_guided: bool,
) -> (f32, f32, f32) {
    let y_srgb = 0.2126 * sr + 0.7152 * sg + 0.0722 * sb;
    let max_s_pre = sr.max(sg).max(sb);
    // Only true shadows (all channels low) are adjusted; bright saturated reds keep full chroma.
    if y_srgb < 0.29 && max_s_pre < 0.34 {
        if sr > sg && sb > sg {
            let w_purp = (1.0 - smoothstep(0.12, 0.28, y_srgb)) * 0.82;
            let excess = sr.min(sb) - sg;
            sr = (sr - excess * w_purp).max(0.0);
            sb = (sb - excess * w_purp).max(0.0);
        } else if sb > sg {
            let chroma_s = max_s_pre - sr.min(sg).min(sb);
            let w_blue = (1.0 - smoothstep(0.14, 0.29, y_srgb))
                * (1.0 - smoothstep(0.12, 0.24, chroma_s))
                * 0.85;
            let excess = sb - sg;
            sb = (sb - excess * w_blue).max(0.0);
        }
    }
    let y_adj = 0.2126 * sr + 0.7152 * sg + 0.0722 * sb;
    let max_s_adj = sr.max(sg).max(sb);
    let shadow_chroma = if vf_guided {
        0.38 + 0.62 * smoothstep(0.02, 0.14, max_s_adj)
    } else {
        0.28 + 0.72 * smoothstep(0.03, 0.26, max_s_adj)
    };
    let headroom = 1.0 - smoothstep(0.82, 0.98, max_s_adj);
    let footroom = smoothstep(0.0, 0.06, sr.min(sg).min(sb));
    let boost_y = if vf_guided {
        smoothstep(0.10, 0.24, y_adj)
    } else {
        smoothstep(0.14, 0.34, y_adj)
    };
    let boost = 1.0 + (sat_target - 1.0) * boost_y * headroom * footroom;
    let eff_sat = shadow_chroma * boost;
    sr = (y_adj + (sr - y_adj) * eff_sat).clamp(0.0, 1.0);
    sg = (y_adj + (sg - y_adj) * eff_sat).clamp(0.0, 1.0);
    sb = (y_adj + (sb - y_adj) * eff_sat).clamp(0.0, 1.0);
    (sr, sg, sb)
}

struct SceneStats {
    gain: f32,
    s005: f32,
    s10: f32,
    s50: f32,
    lin70: f32,
    lin94: f32,
}

/// Backlit-aware exposure gain (1.0 ..= MAX_GAIN) and scene percentiles on Bayer green.
fn estimate_exposure_stats(bayer: &[f32], width: usize, height: usize, cfa: i32) -> SceneStats {
    const MAX_GAIN: f32 = 2.15;
    const HIGHLIGHT_TARGET: f32 = 0.98;
    const TARGET_LIN: f32 = 0.25;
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
        return SceneStats {
            gain: 1.0,
            s005: 0.0,
            s10: 0.0,
            s50: 0.5,
            lin70: 0.25,
            lin94: 0.7,
        };
    }

    let pct_count = |num: u64, den: u64| (total * num) / den;
    let c005 = pct_count(5, 1000).max(1);
    let c10 = pct_count(10, 100);
    let c38 = pct_count(38, 100);
    let c50 = pct_count(50, 100);
    let c55 = pct_count(55, 100);
    let c70 = pct_count(70, 100);
    let c94 = pct_count(94, 100);

    let mut acc = 0u64;
    let (mut b005, mut b10, mut b38, mut b50, mut b55, mut b70, mut b94) =
        (0usize, 32, 96, 128, 128, 160, 220);
    let (mut got005, mut got10, mut got38, mut got50, mut got55, mut got70) =
        (false, false, false, false, false, false);
    for (i, &c) in hist.iter().enumerate() {
        acc += c as u64;
        if !got005 && acc >= c005 {
            b005 = i;
            got005 = true;
        }
        if !got10 && acc >= c10 {
            b10 = i;
            got10 = true;
        }
        if !got38 && acc >= c38 {
            b38 = i;
            got38 = true;
        }
        if !got50 && acc >= c50 {
            b50 = i;
            got50 = true;
        }
        if !got55 && acc >= c55 {
            b55 = i;
            got55 = true;
        }
        if !got70 && acc >= c70 {
            b70 = i;
            got70 = true;
        }
        if acc >= c94 {
            b94 = i;
            break;
        }
    }

    let to_s = |b: usize| (b as f32 + 0.5) / 255.0;
    let s005 = to_s(b005);
    let s10 = to_s(b10);
    let s38 = to_s(b38);
    let s50 = to_s(b50);
    let s55 = to_s(b55);
    let s70 = to_s(b70);
    let s94 = to_s(b94);
    let lin70 = srgb_eotf(s70);
    let lin94 = s94.powf(2.2);
    let hl_cap = (HIGHLIGHT_TARGET / lin94.max(0.05)).clamp(1.0, MAX_GAIN);

    let blended_srgb = 0.45 * s38 + 0.55 * s55;
    let gain = if blended_srgb < 0.04 {
        hl_cap
    } else {
        let blended_lin = blended_srgb.powf(2.2);
        (TARGET_LIN / blended_lin).clamp(1.0, hl_cap)
    };

    SceneStats {
        gain,
        s005,
        s10,
        s50,
        lin70,
        lin94,
    }
}

/// Estimates `(white, white_boost)` within the central 85% margin (so corner LSC gains cannot
/// inflate `white`). Returns `white` in `1.0 ..= MAX_WHITE` for the highlight shoulder and
/// `white_boost` in `1.0 ..= 1.75` to normalize underexposed bright walls up to clean white.
fn estimate_white(
    bayer: &[f32],
    green: &[f32],
    width: usize,
    height: usize,
    cfa: i32,
    cam_to_display: &[f32; 9],
    gain: f32,
) -> (f32, f32, f32) {
    const BINS: usize = 512;
    const MAX_WHITE: f32 = 1.65;
    let mut hist = [0u32; BINS];
    let mut total = 0u32;
    let (x_start, x_end, y_start, y_end) = if width >= 32 && height >= 32 {
        (
            width * 7 / 100,
            width * 93 / 100,
            height * 7 / 100,
            height * 93 / 100,
        )
    } else {
        (0, width, 0, height)
    };
    let span_w = x_end.saturating_sub(x_start).max(1);
    let span_h = y_end.saturating_sub(y_start).max(1);
    // Odd steps visit all four CFA sites
    let step_y = (span_h / 256).max(1) | 1;
    let step_x = (span_w / 256).max(1) | 1;
    let m = cam_to_display;
    for y in (y_start..y_end).step_by(step_y) {
        for x in (x_start..x_end).step_by(step_x) {
            let ch = cfa_channel(cfa, x, y);
            let c = demosaic_chroma_at(bayer, green, width, height, x, y, ch);
            let r = m[0] * c[0] + m[1] * c[1] + m[2] * c[2];
            let g = m[3] * c[0] + m[4] * c[1] + m[5] * c[2];
            let b = m[6] * c[0] + m[7] * c[1] + m[8] * c[2];
            let peak = (r.max(g).max(b) * gain / MAX_WHITE).clamp(0.0, 1.0);
            hist[((peak * BINS as f32) as usize).min(BINS - 1)] += 1;
            total += 1;
        }
    }
    if total == 0 {
        return (1.0, 1.0, 1.0);
    }

    let above_p995 = total / 200;
    let mut acc_hi = 0u32;
    let mut p995_peak = 1.0f32;
    for i in (0..BINS).rev() {
        acc_hi += hist[i];
        if acc_hi > above_p995 {
            p995_peak = ((i + 1) as f32 / BINS as f32 * MAX_WHITE).clamp(0.0, MAX_WHITE);
            break;
        }
    }

    let target_p50 = total / 2;
    let mut acc_lo = 0u32;
    let mut p50_peak = 0.0f32;
    for (i, &cnt) in hist.iter().enumerate() {
        acc_lo += cnt;
        if acc_lo >= target_p50 {
            p50_peak = ((i as f32 + 0.5) / BINS as f32 * MAX_WHITE).clamp(0.0, MAX_WHITE);
            break;
        }
    }

    let white = p995_peak.clamp(1.0, MAX_WHITE);
    let white_boost = if p995_peak > p50_peak * 1.8 && p995_peak >= 0.42 && p995_peak < 0.90 {
        (0.90 / p995_peak).clamp(1.0, 1.75)
    } else {
        1.0
    };
    let p995_raw = p995_peak / gain.max(1e-4);
    (white, white_boost, p995_raw)
}

/// 2D edge-aware bilateral local tone map for high-dynamic-range backlit and harsh-sun scenes.
struct LocalToneMap {
    gw: usize,
    gh: usize,
    grid: Vec<f32>,
    dr_weight: f32,
}

impl LocalToneMap {
    #[allow(clippy::too_many_arguments)]
    fn build(
        green: &[f32],
        w: usize,
        h: usize,
        scale: f32,
        flare: f32,
        inv_flare_span: f32,
        s10_post: f32,
        s94_post: f32,
    ) -> Option<Self> {
        let dr_weight = smoothstep(0.32, 0.65, s94_post - s10_post);
        if dr_weight <= 1e-3 || w < 16 || h < 16 {
            return None;
        }
        let gw = w.clamp(8, 64);
        let gh = ((h * gw) / w).clamp(8, 48);
        let mut grid = vec![0.0f32; gw * gh];
        let mut counts = vec![0u32; gw * gh];

        for y in 0..h {
            let gy = (y * gh / h).min(gh - 1);
            let row = y * w;
            for x in 0..w {
                let gx = (x * gw / w).min(gw - 1);
                let gidx = gy * gw + gx;
                let v = ((green[row + x] * scale - flare) * inv_flare_span).clamp(0.0, 1.0);
                grid[gidx] += srgb_oetf(v);
                counts[gidx] += 1;
            }
        }
        for i in 0..(gw * gh) {
            if counts[i] > 0 {
                grid[i] /= counts[i] as f32;
            }
        }

        // Two passes of 3x3 bilateral smoothing on the coarse grid (prevents cross-edge halos)
        const SIGMA_R_SQ_2: f32 = 2.0 * 0.16 * 0.16;
        const KERNEL: [f32; 9] = [1.0, 2.0, 1.0, 2.0, 4.0, 2.0, 1.0, 2.0, 1.0];
        let mut next = vec![0.0f32; gw * gh];
        for _ in 0..2 {
            for gy in 0..gh {
                for gx in 0..gw {
                    let center = grid[gy * gw + gx];
                    let mut sum = 0.0f32;
                    let mut wsum = 0.0f32;
                    for dy in -1isize..=1 {
                        let ny = (gy as isize + dy).clamp(0, (gh - 1) as isize) as usize;
                        for dx in -1isize..=1 {
                            let nx = (gx as isize + dx).clamp(0, (gw - 1) as isize) as usize;
                            let val = grid[ny * gw + nx];
                            let d = val - center;
                            let spatial = KERNEL[((dy + 1) * 3 + (dx + 1)) as usize];
                            let wt = spatial * (-(d * d) / SIGMA_R_SQ_2).exp();
                            sum += val * wt;
                            wsum += wt;
                        }
                    }
                    next[gy * gw + gx] = sum / wsum.max(1e-6);
                }
            }
            std::mem::swap(&mut grid, &mut next);
        }

        Some(LocalToneMap {
            gw,
            gh,
            grid,
            dr_weight,
        })
    }

    #[inline]
    fn gain_at(&self, u: f32, v: f32, pixel_lin_luma: f32) -> f32 {
        let fx = (u * self.gw as f32 - 0.5).clamp(0.0, (self.gw - 1) as f32);
        let fy = (v * self.gh as f32 - 0.5).clamp(0.0, (self.gh - 1) as f32);
        let cx = (fx + 0.5) as isize;
        let cy = (fy + 0.5) as isize;
        let p_s = srgb_oetf(pixel_lin_luma.clamp(0.0, 1.0));

        const INV_RANGE_SQ: f32 = 1.0 / (0.14 * 0.14);
        let mut sum_g = 0.0f32;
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
                let g_cell = self.grid[row + gx as usize];
                let d_s = p_s - g_cell;
                let t = d_s * d_s * INV_RANGE_SQ;
                let w_rng = 1.0 / ((1.0 + t) * (1.0 + t));
                let w = wx * wy * (w_rng + 1e-4);
                sum_g += w * g_cell;
                w_sum += w;
            }
        }
        let g_s = if w_sum > 1e-9 { sum_g / w_sum } else { p_s };
        let edge_t = smoothstep(0.08, 0.22, (p_s - g_s).abs());
        let local_s = g_s + (p_s - g_s) * edge_t;

        let w_sh = smoothstep(0.085, 0.18, local_s) * (1.0 - smoothstep(0.34, 0.56, local_s));
        let lift = 1.0 + 1.45 * self.dr_weight * w_sh;

        let w_hl = smoothstep(0.70, 0.92, local_s);
        let pull = 1.0 - 0.14 * self.dr_weight * w_hl;

        lift * pull
    }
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

/// Core 16-bit FP16 Bayer RAW -> natural RGBA_8888 renderer (v0.5.1).
///
/// Pipeline:
/// 1. FP16 -> f32 + lens-shading gain map + white-balance normalization
/// 2. Backlit-aware exposure gain (1.0..=2.15x), scene white point / under-white normalization,
///    and adaptive flare black-point estimate
/// 3. Hamilton-Adams 2-pass directional Bayer demosaic (clean fine edges, minimal moire)
/// 4. Per-channel Bayer sensor-clip reconstruction in WB space + camera -> sRGB 3x3 matrix
/// 5. Edge-aware 2D bilateral local tone map for high-DR backlit and harsh-sun scenes
/// 6. Physical sensor-clip white recovery + hue-preserving peak-channel shoulder (KNEE 0.62)
/// 7. 75% luma-preserving tone curve + cool/magenta-calming skin harmony + shadow cast suppression
/// 8. Shadow-aware luma micro-sharpening, shadow chroma smoothing, and noise-adaptive luma denoise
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
    render_fp16_bayer_with_viewfinder(
        raw_f16,
        width,
        height,
        cfa,
        rotation,
        mirror,
        white_point,
        gain_map,
        sensor_to_prophoto,
        display_matrix,
        None,
        out_rgba,
    )
    .map(|(w, h, _)| (w, h))
}

#[allow(clippy::too_many_arguments)]
pub fn render_fp16_bayer_with_viewfinder(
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
    viewfinder: Option<ViewfinderRef<'_>>,
    out_rgba: &mut [u8],
) -> Result<(usize, usize, String), i32> {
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

    let stats = estimate_exposure_stats(&bayer, width, height, cfa);
    let gain = stats.gain;
    let green = demosaic_green_directional(&bayer, width, height, cfa);

    let cam_to_display = [
        ccm[0] * wp[0], ccm[1] * wp[1], ccm[2] * wp[2],
        ccm[3] * wp[0], ccm[4] * wp[1], ccm[5] * wp[2],
        ccm[6] * wp[0], ccm[7] * wp[1], ccm[8] * wp[2],
    ];

    let vf_match = viewfinder.and_then(|vf| {
        viewfinder::fit_viewfinder(
            &bayer,
            &green,
            width,
            height,
            cfa,
            rotation,
            mirror,
            &cam_to_display,
            vf,
        )
    });
    let vf_matrix = vf_match.as_ref().and_then(|m| m.matrix);
    let vf_tone_grid = vf_match.as_ref().and_then(|m| m.tone_grid.as_ref());
    let vf_sat_scale = vf_match.as_ref().map(|m| m.sat_scale).unwrap_or(1.0);
    let vf_tone_active = vf_tone_grid.is_some();
    let vf_colour_active = vf_matrix.is_some();
    let render_report = vf_match
        .as_ref()
        .map(|m| m.report.clone())
        .unwrap_or_default();

    let (mut white, white_boost, p995_raw) =
        estimate_white(&bayer, &green, width, height, cfa, &cam_to_display, gain);
    let mut total_gain = gain * white_boost;
    if stats.s50 < 0.35 && p995_raw > stats.lin70 * 1.05 {
        let p70_cap = (0.47 / stats.lin70.max(0.02)).max(1.0);
        if p70_cap < total_gain {
            white = (white * (p70_cap / total_gain)).max(1.0);
            total_gain = p70_cap;
        }
    }

    let lin005 = srgb_eotf(stats.s005) * total_gain;
    let lin10 = srgb_eotf(stats.s10) * total_gain;
    let lin94_post = stats.lin94 * total_gain;
    let flare = if lin94_post - lin005 > 0.10 {
        (lin005 * 0.74).clamp(0.0015, 0.024)
    } else {
        0.0015
    };
    let inv_flare_span = 1.0 / (1.0 - flare).max(0.5);

    let local_tone = if vf_tone_active {
        None
    } else {
        let s10_post = srgb_oetf(((lin10 - flare) * inv_flare_span).clamp(0.0, 1.0));
        let s94_post = srgb_oetf(((lin94_post - flare) * inv_flare_span).clamp(0.0, 1.0));
        LocalToneMap::build(
            &green,
            width,
            height,
            total_gain,
            flare,
            inv_flare_span,
            s10_post,
            s94_post,
        )
    };

    let mut srgb_buf = vec![0.0f32; pixel_count * 3];
    let mut luma_buf = vec![0.0f32; pixel_count];

    const SAT_BOOST: f32 = 1.05;

    for y in 0..height {
        let v = y as f32 * inv_h;
        for x in 0..width {
            let u = x as f32 * inv_w;
            let ch = cfa_channel(cfa, x, y);
            let wb_rgb = demosaic_chroma_at(&bayer, &green, width, height, x, y, ch);

            let (lsc_r, lsc_g, lsc_b) = if let Some((gm, mw, mh)) = gain_map {
                let gr = sample_gain(gm, mw, mh, u, v, 0).max(0.5);
                let gg = (0.5 * (sample_gain(gm, mw, mh, u, v, 1) + sample_gain(gm, mw, mh, u, v, 2))).max(0.5);
                let gb = sample_gain(gm, mw, mh, u, v, 3).max(0.5);
                (gr, gg, gb)
            } else {
                (1.0, 1.0, 1.0)
            };
            let mut wb_r = wb_rgb[0];
            let mut wb_g = wb_rgb[1];
            let mut wb_b = wb_rgb[2];
            let raw_r = wb_r * wp[0] / lsc_r;
            let raw_g = wb_g * wp[1] / lsc_g;
            let raw_b = wb_b * wp[2] / lsc_b;

            // Daylight sensors clip Green ~1 stop before Red/Blue (producing magenta/pink fringes);
            // reconstruct any clipped Bayer channel from the unclipped pair in white-balanced space.
            if raw_g > 0.82 {
                let g_clip = smoothstep(0.82, 0.95, raw_g);
                let rb_floor = wb_r.min(wb_b);
                if rb_floor > wb_g {
                    wb_g += (rb_floor - wb_g) * g_clip;
                }
            }
            if raw_r > 0.82 {
                let r_clip = smoothstep(0.82, 0.95, raw_r);
                let gb_floor = wb_g.min(wb_b);
                if gb_floor > wb_r {
                    wb_r += (gb_floor - wb_r) * r_clip;
                }
            }
            if raw_b > 0.82 {
                let b_clip = smoothstep(0.82, 0.95, raw_b);
                let rg_floor = wb_r.min(wb_g);
                if rg_floor > wb_b {
                    wb_b += (rg_floor - wb_b) * b_clip;
                }
            }

            let raw_max = raw_r.max(raw_g).max(raw_b);
            let wb_min = wb_r.min(wb_g).min(wb_b);
            let sensor_clip_t = if raw_max > 0.94 && wb_min > 0.94 {
                smoothstep(0.94, 0.99, raw_max) * smoothstep(0.94, 1.04, wb_min)
            } else {
                0.0
            };

            let cr = wb_r * wp[0];
            let cg = wb_g * wp[1];
            let cb = wb_b * wp[2];

            let mut r = (ccm[0] * cr + ccm[1] * cg + ccm[2] * cb).max(0.0);
            let mut g = (ccm[3] * cr + ccm[4] * cg + ccm[5] * cb).max(0.0);
            let mut b = (ccm[6] * cr + ccm[7] * cg + ccm[8] * cb).max(0.0);

            if let Some(m) = vf_matrix {
                let mr = (m[0] * r + m[1] * g + m[2] * b).max(0.0);
                let mg = (m[3] * r + m[4] * g + m[5] * b).max(0.0);
                let mb = (m[6] * r + m[7] * g + m[8] * b).max(0.0);
                if sensor_clip_t > 0.0 && r.min(g).min(b) > 0.85 {
                    let fade = sensor_clip_t;
                    r = mr + (r - mr) * fade;
                    g = mg + (g - mg) * fade;
                    b = mb + (b - mb) * fade;
                } else {
                    r = mr;
                    g = mg;
                    b = mb;
                }
            }

            let (mut sr, mut sg, mut sb) = if let Some(grid) = vf_tone_grid {
                let base_luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                let sg_gain = grid.gain_at(u, v, base_luma);
                r *= sg_gain;
                g *= sg_gain;
                b *= sg_gain;
                let mut lin_luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;

                if sensor_clip_t > 0.0 {
                    r += (lin_luma - r) * sensor_clip_t;
                    g += (lin_luma - g) * sensor_clip_t;
                    b += (lin_luma - b) * sensor_clip_t;
                }

                let max_c = r.max(g).max(b);
                if max_c > 0.88 {
                    let mapped = highlight_shoulder_knee(max_c, 1.30, 0.88);
                    let scale = mapped / max_c;
                    r *= scale;
                    g *= scale;
                    b *= scale;
                    lin_luma *= scale;
                }
                let peak = r.max(g).max(b);
                if peak > 1.0 && lin_luma < 1.0 && peak > lin_luma + 1e-5 {
                    let keep = ((1.0 - lin_luma) / (peak - lin_luma)).clamp(0.0, 1.0);
                    r = lin_luma + (r - lin_luma) * keep;
                    g = lin_luma + (g - lin_luma) * keep;
                    b = lin_luma + (b - lin_luma) * keep;
                }

                if sensor_clip_t > 0.0 {
                    r += (1.0 - r) * sensor_clip_t;
                    g += (1.0 - g) * sensor_clip_t;
                    b += (1.0 - b) * sensor_clip_t;
                }

                let (sr, sg, sb) = (srgb_oetf(r), srgb_oetf(g), srgb_oetf(b));
                let (sr, sg, sb) = calm_magenta_fringe_srgb(sr, sg, sb);
                suppress_shadow_color_casts_srgb(sr, sg, sb, vf_sat_scale, true)
            } else {
                r *= total_gain;
                g *= total_gain;
                b *= total_gain;

                let pre_flare_luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                // Remove adaptive flare pedestal before local tone so deep blacks stay anchored at 0
                r = ((r - flare) * inv_flare_span).max(0.0);
                g = ((g - flare) * inv_flare_span).max(0.0);
                b = ((b - flare) * inv_flare_span).max(0.0);

                let mut lin_luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                if let Some(ltm) = &local_tone {
                    let lg = ltm.gain_at(u, v, lin_luma);
                    r *= lg;
                    g *= lg;
                    b *= lg;
                    lin_luma *= lg;
                }

                // Sensor level, before the gain: a brighter exposure must not bleach unclipped colors
                let sensor_luma = pre_flare_luma / total_gain.max(1e-4);
                if sensor_luma > 1.35 || sensor_clip_t > 0.0 {
                    let luma_desat = ((sensor_luma - 1.35) / 0.85).clamp(0.0, 1.0);
                    let t = luma_desat.max(sensor_clip_t);
                    let w = lin_luma;
                    r += (w - r) * t;
                    g += (w - g) * t;
                    b += (w - b) * t;
                }

                let max_c = r.max(g).max(b);
                if max_c > 0.62 {
                    let mapped = highlight_shoulder(max_c, white);
                    let scale = mapped / max_c;
                    r *= scale;
                    g *= scale;
                    b *= scale;
                }

                // Physically clipped windows/sun reach clean white instead of stopping at grey
                if sensor_clip_t > 0.0 {
                    r += (1.0 - r) * sensor_clip_t;
                    g += (1.0 - g) * sensor_clip_t;
                    b += (1.0 - b) * sensor_clip_t;
                }

                let er = srgb_oetf(r);
                let eg = srgb_oetf(g);
                let eb = srgb_oetf(b);

                let (mut sr, mut sg, mut sb) = apply_tone_luma_preserving(er, eg, eb);
                if !vf_colour_active {
                    let (hr, hg, hb) = skin_harmony_srgb(sr, sg, sb);
                    sr = hr;
                    sg = hg;
                    sb = hb;
                }

                suppress_shadow_color_casts_srgb(
                    sr,
                    sg,
                    sb,
                    if vf_colour_active { 1.0 } else { SAT_BOOST },
                    false,
                )
            };

            let idx = y * width + x;
            sr = sr.clamp(0.0, 1.0);
            sg = sg.clamp(0.0, 1.0);
            sb = sb.clamp(0.0, 1.0);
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

            // Prevent positive sharpening from flat-clipping bright sky/skin highlight edges
            if delta > 0.0 {
                let max_f = r_f.max(g_f).max(b_f);
                if max_f > 0.90 {
                    delta *= (0.97 - max_f).clamp(0.0, 0.07) / 0.07;
                }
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

    Ok((out_w, out_h, render_report))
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
    vcam_render_fp16_bayer_vf(
        raw_f16,
        width,
        height,
        cfa,
        rotation,
        mirror,
        white_point,
        gain_map,
        map_w,
        map_h,
        sensor_to_prophoto,
        display_matrix,
        std::ptr::null(),
        0,
        0,
        0,
        out_rgba,
        std::ptr::null_mut(),
        0,
    )
}

#[no_mangle]
pub unsafe extern "C" fn vcam_render_fp16_bayer_vf(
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
    vf_rgba: *const u8,
    vf_width: i32,
    vf_height: i32,
    vf_match_tone: i32,
    out_rgba: *mut u8,
    report_buf: *mut u8,
    report_cap: i32,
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

    let vf = if !vf_rgba.is_null() && vf_width >= 8 && vf_height >= 8 {
        match (vf_width as usize)
            .checked_mul(vf_height as usize)
            .and_then(|n| n.checked_mul(4))
        {
            Some(vf_len) => Some(ViewfinderRef {
                rgba: slice::from_raw_parts(vf_rgba, vf_len),
                width: vf_width as usize,
                height: vf_height as usize,
                match_tone: vf_match_tone != 0,
            }),
            None => None,
        }
    } else {
        None
    };

    match render_fp16_bayer_with_viewfinder(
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
        vf,
        out_slice,
    ) {
        Ok((_, _, report)) => {
            if !report_buf.is_null() && report_cap > 1 {
                let cap = (report_cap as usize) - 1;
                let bytes = report.as_bytes();
                let n = bytes.len().min(cap);
                std::ptr::copy_nonoverlapping(bytes.as_ptr(), report_buf, n);
                *report_buf.add(n) = 0;
            }
            0
        }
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

    #[test]
    fn underexposed_burst_white_wall_reaches_white() {
        // 60% dark jacket (0.025), 15% mid-skin (0.14), 25% underexposed white wall (0.28)
        let (w, h) = (64usize, 64usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let y = i / w;
                let v = if y < 38 {
                    0.025
                } else if y < 48 {
                    0.14
                } else {
                    0.28
                };
                f32_to_f16_simple(v)
            })
            .collect();
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, &mut out)
            .unwrap();
        let wall = out[(56 * w + 32) * 4];
        assert!(wall >= 236 && wall <= 253, "underexposed white wall was {wall}");
    }

    #[test]
    fn physically_clipped_window_reaches_pure_white() {
        // Corner-boosted gain_map pushes scene white above 1.5 while a central window patch
        // is physically saturated at raw 0.98 across all CFA sites.
        let (w, h) = (64usize, 64usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let in_window = (22..42).contains(&x) && (22..42).contains(&y);
                f32_to_f16_simple(if in_window { 0.98 } else { 0.16 })
            })
            .collect();
        // 3x3 gain map: 2.2 in corners/edges, 1.0 in center
        let gain_map: Vec<f32> = [
            2.2f32, 2.2, 2.2,
            2.2, 1.0, 2.2,
            2.2, 2.2, 2.2,
        ]
        .iter()
        .flat_map(|&g| [g, g, g, g])
        .collect();
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        render_fp16_bayer(
            &raw,
            w,
            h,
            0,
            0,
            false,
            [1.0; 3],
            Some((&gain_map, 3, 3)),
            identity,
            identity,
            &mut out,
        )
        .unwrap();
        let idx = (32 * w + 32) * 4;
        let (r, g, b) = (out[idx], out[idx + 1], out[idx + 2]);
        assert!(r >= 248 && g >= 248 && b >= 248, "clipped window was ({r}, {g}, {b})");
    }

    #[test]
    fn veiling_flare_pedestal_keeps_blacks_deep() {
        // Top half bright (0.55), bottom half dark with veiling-glare flare pedestal (0.014)
        let (w, h) = (64usize, 64usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| f32_to_f16_simple(if i / w < 32 { 0.55 } else { 0.014 }))
            .collect();
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, &mut out)
            .unwrap();
        let dark = out[(48 * w + 32) * 4];
        assert!(dark < 22, "flared black rendered milky grey: {dark}");
    }

    #[test]
    fn blue_shadow_cast_on_black_cloth_is_neutralized() {
        // Top half neutral mid-bright (0.45), bottom half dark cloth with cold blue cast
        let (w, h) = (32usize, 32usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                if y < 16 {
                    f32_to_f16_simple(0.45)
                } else {
                    let v = match cfa_channel(0, x, y) {
                        0 => 0.016,
                        1 | 2 => 0.019,
                        _ => 0.029,
                    };
                    f32_to_f16_simple(v)
                }
            })
            .collect();
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, &mut out)
            .unwrap();
        let idx = (24 * w + 16) * 4;
        let (r, g, b) = (out[idx], out[idx + 1], out[idx + 2]);
        let y = 0.2126 * r as f32 + 0.7152 * g as f32 + 0.0722 * b as f32;
        assert!(y < 55.0, "expected dark cloth, got y={y} ({r}, {g}, {b})");
        assert!((b as i32 - g as i32) <= 5, "blue shadow cast remained: ({r}, {g}, {b})");
    }

    #[test]
    fn skin_tone_calms_magenta_and_avoids_red_clipping() {
        let (in_r, in_g, in_b) = (0.55f32, 0.42f32, 0.43f32);
        let in_sat = (in_r - in_g.min(in_b)) / in_r;
        let (nr, ng, nb) = skin_harmony_srgb(in_r, in_g, in_b);
        let out_sat = (nr - ng.min(nb)) / nr;
        assert!(ng >= nb, "magenta skin cast remained: ({nr:.4}, {ng:.4}, {nb:.4})");
        assert!(
            out_sat <= in_sat,
            "skin redness increased: sat {in_sat:.4} -> {out_sat:.4}"
        );

        let (hr, hg, hb) = (0.86f32, 0.62f32, 0.54f32);
        let (tr, tg, _tb) = apply_tone_luma_preserving(hr, hg, hb);
        assert!(tr < 0.96, "hot sunlit skin red clipped: {tr:.4}");
        assert!(
            tr / tg <= hr / hg + 0.02,
            "tone shifted skin red hotter: {:.4} -> {:.4}",
            hr / hg,
            tr / tg
        );
    }

    #[test]
    fn high_dr_local_tone_lifts_shaded_region_without_edge_halo() {
        // High-DR scene: top 31 rows bright sky (0.92), bottom-left dark (0.03),
        // bottom-right shaded foreground face patch (0.075), thin 0.004 border to keep flare low.
        let (w, h) = (64usize, 64usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let v = if y < 31 {
                    0.92
                } else if x < 4 {
                    0.004
                } else if x < 32 {
                    0.03
                } else {
                    0.075
                };
                f32_to_f16_simple(v)
            })
            .collect();
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, &mut out)
            .unwrap();
        let shaded = out[(48 * w + 48) * 4];
        let edge_dark = out[(34 * w + 16) * 4];
        let interior_dark = out[(56 * w + 16) * 4];
        assert!(shaded >= 84, "shaded face patch was not lifted enough: {shaded}");
        assert!(
            (edge_dark as i32 - interior_dark as i32).abs() <= 4,
            "local tone halo at sharp boundary: edge={edge_dark}, interior={interior_dark}"
        );
    }

    #[test]
    fn saturated_scarlet_red_stays_bright_and_continuous() {
        // Realistic sRGB CCM with negative green off-diagonal on saturated red:
        // Left red (R=0.45, G=0.04, B=0.04) has y_raw > 0 with g_raw < 0;
        // Right purer red (R=0.45, G=0.02, B=0.04) crosses near y_raw <= 0.
        let (w, h) = (32usize, 32usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let v = if y < 16 {
                    0.55
                } else {
                    let g = if x < 16 { 0.04 } else { 0.02 };
                    match cfa_channel(0, x, y) {
                        0 => 0.45,
                        1 | 2 => g,
                        _ => 0.04,
                    }
                };
                f32_to_f16_simple(v)
            })
            .collect();
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let display = [
            1.35, -0.25, -0.10,
            -0.28, 1.38, -0.10,
            -0.04, -0.20, 1.24,
        ];
        let mut out = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw, w, h, 0, 0, false, [1.0; 3], None, identity, display, &mut out)
            .unwrap();
        let left_r = out[(24 * w + 8) * 4];
        let right_r = out[(24 * w + 24) * 4];
        assert!(left_r >= 170 && right_r >= 170, "scarlet red crushed: left={left_r}, right={right_r}");
        assert!(
            (left_r as i32 - right_r as i32).abs() <= 12,
            "scarlet red discontinuity: left={left_r}, right={right_r}"
        );
    }

    #[test]
    fn green_only_sensor_clip_produces_white_not_magenta_and_keeps_blue_sky() {
        // Daylight white balance where Green clips ~1 stop before Red and Blue
        let (w, h) = (64usize, 64usize);
        let wp = [0.48f32, 1.0, 0.58];
        let s2p = [1.0 / wp[0], 0.0, 0.0, 0.0, 1.0 / wp[1], 0.0, 0.0, 0.0, 1.0 / wp[2]];
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let (r, g, b) = match (x < 32, y < 32) {
                    (true, true) => (0.67, 1.00, 0.81),   // green-clipped white highlight
                    (false, true) => (0.54, 0.92, 0.63),  // half-clipped transition highlight
                    (true, false) => (0.20, 0.80, 0.68),  // bright unclipped blue sky
                    (false, false) => (0.08, 0.16, 0.09), // mid-grey wall
                };
                let v = match cfa_channel(0, x, y) {
                    0 => r,
                    1 | 2 => g,
                    _ => b,
                };
                f32_to_f16_simple(v)
            })
            .collect();
        let mut out = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw, w, h, 0, 0, false, wp, None, s2p, identity, &mut out).unwrap();

        let clip_idx = (16 * w + 16) * 4;
        let (cr, cg, cb) = (out[clip_idx], out[clip_idx + 1], out[clip_idx + 2]);
        assert!(
            cr >= 246 && cg >= 246 && cb >= 246 && (cr as i32 - cg as i32).abs() <= 4,
            "green-clipped white turned magenta: ({cr}, {cg}, {cb})"
        );

        let half_idx = (16 * w + 48) * 4;
        let (hr, hg, hb) = (out[half_idx], out[half_idx + 1], out[half_idx + 2]);
        assert!(
            (hr as i32 - hg as i32).abs() <= 8 && (hb as i32 - hg as i32).abs() <= 8,
            "half-clipped highlight turned pink: ({hr}, {hg}, {hb})"
        );

        let sky_idx = (48 * w + 16) * 4;
        let (sr, sg, sb) = (out[sky_idx], out[sky_idx + 1], out[sky_idx + 2]);
        assert!(
            sb as i32 - sr as i32 >= 35,
            "blue sky was bleached: ({sr}, {sg}, {sb})"
        );
    }

    #[test]
    fn backlit_cool_purple_skin_is_gently_warmed() {
        let (ir, ig, ib) = (128.0 / 255.0, 108.0 / 255.0, 120.0 / 255.0);
        let (_nr, ng, nb) = skin_harmony_srgb(ir, ig, ib);
        assert!(
            (nb - ng) < (ib - ig) * 0.65,
            "cool purple backlit skin not warmed: B-G {:.4} -> {:.4}",
            ib - ig,
            nb - ng
        );

        // Saturated purple (sat = 0.64) must remain unchanged
        let (pr, pg, pb) = (0.55f32, 0.20f32, 0.48f32);
        let (or, og, ob) = skin_harmony_srgb(pr, pg, pb);
        assert_eq!((or, og, ob), (pr, pg, pb));
    }

    fn luma709(r: u8, g: u8, b: u8) -> f32 {
        0.2126 * r as f32 + 0.7152 * g as f32 + 0.0722 * b as f32
    }

    fn raw_to_out_coord(x: usize, y: usize, w: usize, h: usize, rot: i32, mirror: bool) -> (usize, usize) {
        let out_w = if rot == 90 || rot == 270 { h } else { w };
        let (mut dx, dy) = match rot {
            90 => (h - 1 - y, x),
            180 => (w - 1 - x, h - 1 - y),
            270 => (y, w - 1 - x),
            _ => (x, y),
        };
        if mirror {
            dx = out_w - 1 - dx;
        }
        (dx, dy)
    }

    #[test]
    fn viewfinder_guided_selfie_with_black_jacket_matches_vf_face_without_red_clip() {
        let (w, h) = (128usize, 96usize);
        let (out_w, out_h) = (96usize, 128usize);
        let (rot, mirror) = (90i32, true);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let (ox, oy) = raw_to_out_coord(x, y, w, h, rot, mirror);
                let (r, g, b) = if oy >= 58 {
                    (0.02, 0.02, 0.02)
                } else if (20..58).contains(&oy) && (24..72).contains(&ox) {
                    (0.31, 0.22, 0.18)
                } else {
                    (0.28, 0.28, 0.28)
                };
                let v = match cfa_channel(0, x, y) {
                    0 => r,
                    1 | 2 => g,
                    _ => b,
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (72usize, 96usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let oy = vy * out_h / vf_h;
            for vx in 0..vf_w {
                let ox = vx * out_w / vf_w;
                let (r, g, b) = if oy >= 58 {
                    (45, 47, 57)
                } else if (20..58).contains(&oy) && (24..72).contains(&ox) {
                    (226, 170, 152)
                } else {
                    (172, 175, 170)
                };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = r;
                vf_rgba[idx + 1] = g;
                vf_rgba[idx + 2] = b;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (rw, rh, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, rot, mirror, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();
        assert_eq!((rw, rh), (out_w, out_h));
        assert!(report.contains("VF tone+colour"), "unexpected report: {report}");

        let skin_idx = (38 * out_w + 48) * 4;
        let skin_y = luma709(out[skin_idx], out[skin_idx + 1], out[skin_idx + 2]);
        assert!(
            (168.0..=194.0).contains(&skin_y),
            "skin Y={skin_y:.1} ({},{},{}), report={report}",
            out[skin_idx],
            out[skin_idx + 1],
            out[skin_idx + 2]
        );
        assert!(
            out[skin_idx] <= 242,
            "skin R clipped: {}, report={report}",
            out[skin_idx]
        );
        let clipped_r = out.chunks_exact(4).filter(|p| p[0] >= 254).count();
        assert_eq!(clipped_r, 0, "found {clipped_r} pixels with R>=254");

        let win_idx = (10 * out_w + 10) * 4;
        let win_y = luma709(out[win_idx], out[win_idx + 1], out[win_idx + 2]);
        assert!(
            (160.0..=188.0).contains(&win_y),
            "window frame Y={win_y:.1}, report={report}"
        );
    }

    #[test]
    fn viewfinder_guided_dominant_sky_lifts_dark_garden_without_edge_halo() {
        let (w, h) = (128usize, 128usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let (r, g, b) = if y < 72 {
                    let s = if x < 64 { 0.74 } else { 0.86 };
                    (s, s, s)
                } else if (96..120).contains(&y) && (40..72).contains(&x) {
                    (0.09, 0.02, 0.02)
                } else {
                    (0.032, 0.032, 0.032)
                };
                let v = match cfa_channel(0, x, y) {
                    0 => r,
                    1 | 2 => g,
                    _ => b,
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let y = vy * h / vf_h;
            for vx in 0..vf_w {
                let x = vx * w / vf_w;
                let (r, g, b) = if y < 72 {
                    if x < 64 {
                        (206, 212, 224)
                    } else {
                        (222, 227, 236)
                    }
                } else if (96..120).contains(&y) && (40..72).contains(&x) {
                    (148, 46, 46)
                } else {
                    (106, 104, 98)
                };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = r;
                vf_rgba[idx + 1] = g;
                vf_rgba[idx + 2] = b;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();

        let wall_int = (104 * w + 100) * 4;
        let wall_y = luma709(out[wall_int], out[wall_int + 1], out[wall_int + 2]);
        assert!(wall_y >= 88.0, "garden wall Y={wall_y:.1}, report={report}");

        let wall_edge = (74 * w + 100) * 4;
        let wall_edge_y = luma709(out[wall_edge], out[wall_edge + 1], out[wall_edge + 2]);
        assert!(
            (wall_edge_y - wall_y).abs() <= 6.0,
            "wall halo at sky boundary: edge={wall_edge_y:.1}, interior={wall_y:.1}"
        );

        let left_sky = (32 * w + 28) * 4;
        let right_sky = (32 * w + 96) * 4;
        let sky_edge = (69 * w + 96) * 4;
        let left_sky_y = luma709(out[left_sky], out[left_sky + 1], out[left_sky + 2]);
        let right_sky_y = luma709(out[right_sky], out[right_sky + 1], out[right_sky + 2]);
        let sky_edge_y = luma709(out[sky_edge], out[sky_edge + 1], out[sky_edge + 2]);
        let sky_max = (0..72)
            .flat_map(|y| (0..w).map(move |x| (y * w + x) * 4))
            .map(|idx| out[idx].max(out[idx + 1]).max(out[idx + 2]))
            .max()
            .unwrap();
        assert!(sky_max < 250, "sky clipped: max={sky_max}");
        assert!(
            right_sky_y - left_sky_y >= 6.0,
            "cloud contrast lost: left={left_sky_y:.1}, right={right_sky_y:.1}"
        );
        assert!(
            (sky_edge_y - right_sky_y).abs() <= 6.0,
            "sky halo at wall boundary: edge={sky_edge_y:.1}, interior={right_sky_y:.1}"
        );

        let pot = (108 * w + 56) * 4;
        assert!(
            out[pot] >= 120 && out[pot] > out[pot + 1].saturating_mul(2),
            "red pot lost saturation: ({},{},{}), report={report}",
            out[pot],
            out[pot + 1],
            out[pot + 2]
        );
    }

    #[test]
    fn small_sky_patch_preserves_unclipped_cloud_gradation_without_255_blowout() {
        let (w, h) = (128usize, 128usize);
        let wp = [0.55f32, 1.0, 0.62];
        let s2p = [1.0 / wp[0], 0.0, 0.0, 0.0, 1.0 / wp[1], 0.0, 0.0, 0.0, 1.0 / wp[2]];
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let (r, g, b) = if y < 18 {
                    let s = if x < 64 { 0.86 } else { 0.92 };
                    (s * wp[0], s, s * wp[2])
                } else if (70..108).contains(&y) && (28..64).contains(&x) {
                    (0.30, 0.03, 0.03)
                } else {
                    (0.11 * wp[0], 0.11, 0.11 * wp[2])
                };
                let v = match cfa_channel(0, x, y) {
                    0 => r,
                    1 | 2 => g,
                    _ => b,
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let y = vy * h / vf_h;
            for vx in 0..vf_w {
                let x = vx * w / vf_w;
                let (r, g, b) = if y < 18 {
                    if x < 64 { (215, 215, 215) } else { (232, 232, 232) }
                } else if (70..108).contains(&y) && (28..64).contains(&x) {
                    (185, 45, 45)
                } else {
                    (96, 96, 96)
                };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = r;
                vf_rgba[idx + 1] = g;
                vf_rgba[idx + 2] = b;
            }
        }

        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        for (label, maybe_vf) in [("fallback", None), ("viewfinder", Some(vf))] {
            let mut out = vec![0u8; w * h * 4];
            render_fp16_bayer_with_viewfinder(
                &raw, w, h, 0, 0, false, wp, None, s2p, identity, maybe_vf, &mut out,
            )
            .unwrap();
            let sky_max = (0..18)
                .flat_map(|y| (0..w).map(move |x| (y * w + x) * 4))
                .map(|idx| out[idx].max(out[idx + 1]).max(out[idx + 2]))
                .max()
                .unwrap();
            assert!(sky_max <= 249, "{label}: sky blew out to {sky_max}");
            let left_idx = (9 * w + 32) * 4;
            let right_idx = (9 * w + 96) * 4;
            let left_y = luma709(out[left_idx], out[left_idx + 1], out[left_idx + 2]);
            let right_y = luma709(out[right_idx], out[right_idx + 1], out[right_idx + 2]);
            assert!(
                right_y - left_y >= 3.0,
                "{label}: sky gradation lost: left={left_y:.1}, right={right_y:.1}"
            );
            let bucket = (88 * w + 46) * 4;
            assert!(out[bucket] >= 145, "{label}: bucket R={}", out[bucket]);
        }
    }

    #[test]
    fn moved_branch_between_viewfinder_and_raw_causes_no_ghost_halo() {
        let (w, h) = (128usize, 128usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let v = if y < 64 {
                    if (58..70).contains(&x) && (12..56).contains(&y) {
                        0.035
                    } else {
                        0.78
                    }
                } else {
                    0.04
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let y = vy * h / vf_h;
            let c = if y < 64 { 215u8 } else { 96u8 };
            for vx in 0..vf_w {
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = c;
                vf_rgba[idx + 1] = c;
                vf_rgba[idx + 2] = c;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();

        let branch_idx = (34 * w + 64) * 4;
        let branch_y = luma709(out[branch_idx], out[branch_idx + 1], out[branch_idx + 2]);
        assert!(branch_y < 90.0, "moved branch ghost-lifted to Y={branch_y:.1}, report={report}");

        let sky_int = (34 * w + 20) * 4;
        let sky_near_l = (34 * w + 55) * 4;
        let sky_near_r = (34 * w + 72) * 4;
        let int_y = luma709(out[sky_int], out[sky_int + 1], out[sky_int + 2]);
        let near_l_y = luma709(out[sky_near_l], out[sky_near_l + 1], out[sky_near_l + 2]);
        let near_r_y = luma709(out[sky_near_r], out[sky_near_r + 1], out[sky_near_r + 2]);
        assert!(
            (near_l_y - int_y).abs() <= 7.0 && (near_r_y - int_y).abs() <= 7.0,
            "branch halo on sky: int={int_y:.1}, near_l={near_l_y:.1}, near_r={near_r_y:.1}"
        );
    }

    #[test]
    fn clipped_255_viewfinder_sky_still_recovers_16bit_raw_cloud_texture() {
        let (w, h) = (128usize, 128usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let v = if y < 64 {
                    if x < 64 { 0.70 } else { 0.90 }
                } else if x < 64 {
                    0.06
                } else {
                    0.10
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let y = vy * h / vf_h;
            for vx in 0..vf_w {
                let x = vx * w / vf_w;
                let c = if y < 64 { 255u8 } else if x < 64 { 85u8 } else { 110u8 };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = c;
                vf_rgba[idx + 1] = c;
                vf_rgba[idx + 2] = c;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();

        let sky_max = (0..64)
            .flat_map(|y| (0..w).map(move |x| (y * w + x) * 4))
            .map(|idx| out[idx].max(out[idx + 1]).max(out[idx + 2]))
            .max()
            .unwrap();
        assert!(sky_max <= 249, "clipped VF sky stayed blown: max={sky_max}, report={report}");

        let dim_idx = (32 * w + 32) * 4;
        let bright_idx = (32 * w + 96) * 4;
        let dim_y = luma709(out[dim_idx], out[dim_idx + 1], out[dim_idx + 2]);
        let bright_y = luma709(out[bright_idx], out[bright_idx + 1], out[bright_idx + 2]);
        assert!(
            bright_y - dim_y >= 5.0,
            "16-bit cloud texture lost: dim={dim_y:.1}, bright={bright_y:.1}"
        );
    }

    #[test]
    fn night_mode_viewfinder_matches_wb_only_and_still_lifts_dark_scene() {
        let (w, h) = (128usize, 128usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let base = if x < 42 {
                    0.05
                } else if x < 86 {
                    0.07
                } else {
                    0.09
                };
                let v = match cfa_channel(0, x, i / w) {
                    0 => base * 0.92,
                    1 | 2 => base * 1.15,
                    _ => base * 0.95,
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            for vx in 0..vf_w {
                let x = vx * w / vf_w;
                let (r, g, b) = if x < 42 {
                    (21, 18, 15)
                } else if x < 86 {
                    (27, 23, 20)
                } else {
                    (33, 28, 24)
                };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = r;
                vf_rgba[idx + 1] = g;
                vf_rgba[idx + 2] = b;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: false,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();

        let mid_idx = (64 * w + 64) * 4;
        let mid_y = luma709(out[mid_idx], out[mid_idx + 1], out[mid_idx + 2]);
        assert!(mid_y >= 95.0, "night scene stayed too dark: Y={mid_y:.1}, report={report}");
        assert!(
            out[mid_idx] >= out[mid_idx + 1],
            "night WB did not warm green tint: ({},{},{}), report={report}",
            out[mid_idx],
            out[mid_idx + 1],
            out[mid_idx + 2]
        );
    }

    #[test]
    fn fallback_without_viewfinder_handles_55pct_sky_and_55pct_black_jacket() {
        let (w, h) = (128usize, 128usize);
        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];

        // Scene A: 55% sky + 45% dark garden with thin crevice
        let raw_a: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let v = if y < 70 {
                    0.82
                } else if x < 6 {
                    0.003
                } else {
                    0.038
                };
                f32_to_f16_simple(v)
            })
            .collect();
        let mut out_a = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw_a, w, h, 0, 0, false, [1.0; 3], None, identity, identity, &mut out_a)
            .unwrap();
        let garden_idx = (100 * w + 64) * 4;
        let garden_y = luma709(out_a[garden_idx], out_a[garden_idx + 1], out_a[garden_idx + 2]);
        let sky_max = (0..70)
            .flat_map(|y| (0..w).map(move |x| (y * w + x) * 4))
            .map(|idx| out_a[idx].max(out_a[idx + 1]).max(out_a[idx + 2]))
            .max()
            .unwrap();
        assert!(garden_y >= 78.0, "fallback garden crushed: Y={garden_y:.1}");
        assert!(sky_max <= 248, "fallback sky clipped: max={sky_max}");

        // Scene B: 55% black jacket + 25% warm skin + 20% shaded window
        let raw_b: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let (r, g, b) = if y >= 58 {
                    (0.02, 0.02, 0.02)
                } else if (18..58).contains(&y) && (13..115).contains(&x) {
                    (0.31, 0.22, 0.18)
                } else {
                    (0.28, 0.28, 0.28)
                };
                let v = match cfa_channel(0, x, y) {
                    0 => r,
                    1 | 2 => g,
                    _ => b,
                };
                f32_to_f16_simple(v)
            })
            .collect();
        let mut out_b = vec![0u8; w * h * 4];
        render_fp16_bayer(&raw_b, w, h, 0, 0, false, [1.0; 3], None, identity, identity, &mut out_b)
            .unwrap();
        let skin_idx = (38 * w + 64) * 4;
        let skin_y = luma709(out_b[skin_idx], out_b[skin_idx + 1], out_b[skin_idx + 2]);
        assert!(
            skin_y <= 198.0,
            "fallback skin blown: Y={skin_y:.1} ({},{},{})",
            out_b[skin_idx],
            out_b[skin_idx + 1],
            out_b[skin_idx + 2]
        );
        assert!(
            out_b[skin_idx] <= 246,
            "fallback skin R clipped: {}",
            out_b[skin_idx]
        );
    }

    #[test]
    fn parallax_warm_frame_over_cool_sky_does_not_tint_neutral_truck_cyan() {
        let (w, h) = (128usize, 128usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let (r, g, b) = if y < 26 {
                    // Wide warm brown foreground bar (shifted down due to 3D parallax in RAW)
                    (0.14, 0.07, 0.03)
                } else if (44..68).contains(&y) && (20..48).contains(&x) {
                    // Neutral shaded truck patch
                    (0.22, 0.22, 0.22)
                } else if y < 76 {
                    // Bright sky
                    (0.78, 0.78, 0.78)
                } else {
                    // Golden-lit warm fence
                    (0.32, 0.20, 0.10)
                };
                let v = match cfa_channel(0, x, y) {
                    0 => r,
                    1 | 2 => g,
                    _ => b,
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let y = vy * h / vf_h;
            for vx in 0..vf_w {
                let x = vx * w / vf_w;
                let (r, g, b) = if vy < 6 {
                    // Bar ends at y=12 in VF, so y=12..26 pairs warm RAW bar with cool blue VF sky
                    (112, 82, 56)
                } else if (44..68).contains(&y) && (20..48).contains(&x) {
                    (156, 156, 156)
                } else if y < 76 {
                    (205, 228, 248)
                } else {
                    (182, 138, 92)
                };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = r;
                vf_rgba[idx + 1] = g;
                vf_rgba[idx + 2] = b;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();

        let truck = (56 * w + 34) * 4;
        let (tr, tg, tb) = (out[truck], out[truck + 1], out[truck + 2]);
        assert!(
            (tb as i32 - tr as i32).abs() <= 12,
            "neutral truck tinted cyan: ({tr},{tg},{tb}), report={report}"
        );
    }

    #[test]
    fn milky_hazed_viewfinder_floor_preserves_dark_cabin_contrast_and_sun_shade_separation() {
        let (w, h) = (128usize, 128usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let v = if y < 52 {
                    0.78
                } else if y < 88 {
                    if x < 64 { 0.085 } else { 0.24 }
                } else {
                    0.010
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let y = vy * h / vf_h;
            for vx in 0..vf_w {
                let x = vx * w / vf_w;
                let (r, g, b) = if y < 52 {
                    (220, 225, 232)
                } else if y < 88 {
                    if x < 64 {
                        (140, 138, 134)
                    } else {
                        (145, 143, 138)
                    }
                } else {
                    (58, 56, 55)
                };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = r;
                vf_rgba[idx + 1] = g;
                vf_rgba[idx + 2] = b;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();

        let indoor_idx = (108 * w + 64) * 4;
        let indoor_y = luma709(out[indoor_idx], out[indoor_idx + 1], out[indoor_idx + 2]);
        let shaded_idx = (70 * w + 32) * 4;
        let shaded_y = luma709(out[shaded_idx], out[shaded_idx + 1], out[shaded_idx + 2]);
        let sunlit_idx = (70 * w + 96) * 4;
        let sunlit_y = luma709(out[sunlit_idx], out[sunlit_idx + 1], out[sunlit_idx + 2]);
        assert!(
            indoor_y <= 46.0,
            "indoor frame stayed milky: Y={indoor_y:.1}, report={report}"
        );
        assert!(
            sunlit_y - shaded_y >= 15.0,
            "sun/shade flattened: shaded={shaded_y:.1}, sunlit={sunlit_y:.1}, report={report}"
        );
    }

    #[test]
    fn viewfinder_tone_branch_suppresses_blue_shadow_cast_and_magenta_skin_fringe() {
        let (w, h) = (128usize, 128usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let (r, g, b) = if y < 64 {
                    (0.26, 0.26, 0.26)
                } else if x < 64 {
                    // Dark pants with cold blue cast above raw 0.018
                    (0.019, 0.021, 0.033)
                } else {
                    // Corner skin patch with LSC magenta fringe (B > G)
                    (0.20, 0.12, 0.15)
                };
                let v = match cfa_channel(0, x, y) {
                    0 => r,
                    1 | 2 => g,
                    _ => b,
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let y = vy * h / vf_h;
            for vx in 0..vf_w {
                let x = vx * w / vf_w;
                let (r, g, b) = if y < 64 {
                    (175, 175, 175)
                } else if x < 64 {
                    (16, 17, 24)
                } else {
                    (150, 106, 124)
                };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = r;
                vf_rgba[idx + 1] = g;
                vf_rgba[idx + 2] = b;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();

        let pants = (96 * w + 32) * 4;
        let (pr, pg, pb) = (out[pants], out[pants + 1], out[pants + 2]);
        assert!(
            pb as i32 - pg as i32 <= 5,
            "dark pants blue cast remained: ({pr},{pg},{pb}), report={report}"
        );

        let skin = (96 * w + 96) * 4;
        let (sr, sg, sb) = (out[skin], out[skin + 1], out[skin + 2]);
        assert!(
            sb as i32 <= sg as i32 + 4,
            "corner magenta skin fringe remained: ({sr},{sg},{sb}), report={report}"
        );
    }

    #[test]
    fn large_handheld_shift_still_aligns_smoothly_without_dropping_to_fallback() {
        let (w, h) = (128usize, 128usize);
        let scene_val = |x: i32, y: i32| -> f32 {
            let x = x.clamp(0, (w - 1) as i32);
            let y = y.clamp(0, (h - 1) as i32);
            match (x < 40, x < 88, y < 44, y < 84) {
                (true, _, true, _) => 0.80,
                (false, true, true, _) => 0.22,
                (false, false, true, _) => 0.55,
                (true, _, false, true) => 0.14,
                (false, true, false, true) => 0.68,
                (false, false, false, true) => 0.08,
                (true, _, false, false) => 0.36,
                (false, true, false, false) => 0.05,
                _ => 0.45,
            }
        };

        let raw: Vec<u16> = (0..w * h)
            .map(|i| f32_to_f16_simple(scene_val((i % w) as i32, (i / w) as i32)))
            .collect();

        // Shift viewfinder by ~17.2% horizontally (+11px in 64x64 = +22px in 128x128)
        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let sy = (vy as i32) * 2 - 14;
            for vx in 0..vf_w {
                let sx = (vx as i32) * 2 - 22;
                let v = srgb_oetf(scene_val(sx, sy));
                let c = (v * 255.0 + 0.5) as u8;
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = c;
                vf_rgba[idx + 1] = c;
                vf_rgba[idx + 2] = c;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();
        assert!(
            report.contains("VF tone+colour"),
            "large 17% shift dropped out of VF alignment: report={report}"
        );
    }

    #[test]
    fn indoor_mirror_selfie_matches_viewfinder_brightness_white_ceiling_and_saturation() {
        // Mirrors v1.36.10 183210 vs Viewfinder 183240:
        // 45% black sweater, 20% bright wall, 15% mid wall, 12% warm skin, 8% red blanket.
        // RAW is linear DNG (-0.65 EV on midtones, flatter colorimetric saturation) vs vivid VF.
        let (w, h) = (128usize, 128usize);
        let raw: Vec<u16> = (0..w * h)
            .map(|i| {
                let x = i % w;
                let y = i / w;
                let (r, g, b) = if y >= 70 && x < 92 {
                    // Black ribbed sweater (~45% of frame) with tiny sensor black floor
                    (0.0055, 0.0055, 0.0052)
                } else if y >= 70 {
                    // Warm red blanket in shadow (~8% of frame), flatter raw colorimetric RGB
                    (0.11, 0.042, 0.036)
                } else if (28..70).contains(&y) && (42..86).contains(&x) {
                    // Lit warm cheek/skin (~12% of frame), flatter raw colorimetric RGB
                    (0.16, 0.105, 0.080)
                } else if x < 54 {
                    // Bright warm-white wall (~20% of frame)
                    (0.76, 0.75, 0.71)
                } else {
                    // Mid-lit wall (~15% of frame)
                    (0.32, 0.28, 0.22)
                };
                let v = match cfa_channel(0, x, y) {
                    0 => r,
                    1 | 2 => g,
                    _ => b,
                };
                f32_to_f16_simple(v)
            })
            .collect();

        let (vf_w, vf_h) = (64usize, 64usize);
        let mut vf_rgba = vec![255u8; vf_w * vf_h * 4];
        for vy in 0..vf_h {
            let y = vy * h / vf_h;
            for vx in 0..vf_w {
                let x = vx * w / vf_w;
                let (r, g, b) = if y >= 70 && x < 92 {
                    (14, 14, 14)
                } else if y >= 70 {
                    (147, 81, 72)
                } else if (28..70).contains(&y) && (42..86).contains(&x) {
                    (159, 113, 89)
                } else if x < 54 {
                    (254, 253, 247)
                } else {
                    (200, 186, 161)
                };
                let idx = (vy * vf_w + vx) * 4;
                vf_rgba[idx] = r;
                vf_rgba[idx + 1] = g;
                vf_rgba[idx + 2] = b;
            }
        }

        let identity = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        let mut out = vec![0u8; w * h * 4];
        let vf = ViewfinderRef {
            rgba: &vf_rgba,
            width: vf_w,
            height: vf_h,
            match_tone: true,
        };
        let (_, _, report) = render_fp16_bayer_with_viewfinder(
            &raw, w, h, 0, 0, false, [1.0; 3], None, identity, identity, Some(vf), &mut out,
        )
        .unwrap();

        let hsv_sat = |idx: usize| -> f32 {
            let (r, g, b) = (out[idx] as f32, out[idx + 1] as f32, out[idx + 2] as f32);
            let mx = r.max(g).max(b);
            let mn = r.min(g).min(b);
            if mx <= 1.0 { 0.0 } else { (mx - mn) / mx }
        };

        let bright_wall = (20 * w + 24) * 4;
        let bright_y = luma709(out[bright_wall], out[bright_wall + 1], out[bright_wall + 2]);
        assert!(
            bright_y >= 240.0,
            "bright wall capped grey: Y={bright_y:.1} ({},{},{}), report={report}",
            out[bright_wall], out[bright_wall + 1], out[bright_wall + 2]
        );

        let mid_wall = (20 * w + 100) * 4;
        let mid_y = luma709(out[mid_wall], out[mid_wall + 1], out[mid_wall + 2]);
        assert!(
            mid_y >= 176.0,
            "mid wall darkened: Y={mid_y:.1}, report={report}"
        );

        let cheek = (48 * w + 64) * 4;
        let cheek_y = luma709(out[cheek], out[cheek + 1], out[cheek + 2]);
        let cheek_s = hsv_sat(cheek);
        assert!(
            cheek_y >= 112.0 && cheek_s >= 0.40,
            "cheek pale/dark: Y={cheek_y:.1} S={cheek_s:.2} ({},{},{}), report={report}",
            out[cheek], out[cheek + 1], out[cheek + 2]
        );

        let blanket = (100 * w + 110) * 4;
        let blanket_y = luma709(out[blanket], out[blanket + 1], out[blanket + 2]);
        let blanket_s = hsv_sat(blanket);
        assert!(
            blanket_y >= 85.0 && blanket_s >= 0.47,
            "red blanket pale/dark: Y={blanket_y:.1} S={blanket_s:.2} ({},{},{}), report={report}",
            out[blanket], out[blanket + 1], out[blanket + 2]
        );

        let sweater = (100 * w + 40) * 4;
        let sweater_y = luma709(out[sweater], out[sweater + 1], out[sweater + 2]);
        assert!(
            sweater_y <= 22.0,
            "black sweater lifted: Y={sweater_y:.1}, report={report}"
        );
    }
}
