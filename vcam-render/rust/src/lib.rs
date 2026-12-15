use std::os::raw::c_char;
use std::slice;

const VERSION_CSTR: &[u8] = b"0.2.1\0";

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

/// Safe clamped pixel lookup on the normalized Bayer plane.
#[inline]
fn at(buf: &[f32], w: usize, h: usize, x: isize, y: isize) -> f32 {
    let cx = x.clamp(0, (w - 1) as isize) as usize;
    let cy = y.clamp(0, (h - 1) as isize) as usize;
    buf[cy * w + cx]
}

/// Malvar-He-Cutler (2004) 5x5 gradient-corrected linear Bayer demosaic for one pixel.
#[inline]
fn demosaic_mhc(buf: &[f32], w: usize, h: usize, x: usize, y: usize, ch: usize) -> [f32; 3] {
    let ix = x as isize;
    let iy = y as isize;
    let c = buf[y * w + x];

    let n1 = at(buf, w, h, ix, iy - 1);
    let s1 = at(buf, w, h, ix, iy + 1);
    let w1 = at(buf, w, h, ix - 1, iy);
    let e1 = at(buf, w, h, ix + 1, iy);

    let nw = at(buf, w, h, ix - 1, iy - 1);
    let ne = at(buf, w, h, ix + 1, iy - 1);
    let sw = at(buf, w, h, ix - 1, iy + 1);
    let se = at(buf, w, h, ix + 1, iy + 1);

    let n2 = at(buf, w, h, ix, iy - 2);
    let s2 = at(buf, w, h, ix, iy + 2);
    let w2 = at(buf, w, h, ix - 2, iy);
    let e2 = at(buf, w, h, ix + 2, iy);

    match ch {
        0 => {
            let g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125;
            let b = (6.0 * c + 2.0 * (nw + ne + sw + se) - 1.5 * (n2 + s2 + w2 + e2)) * 0.125;
            [c, g.max(0.0), b.max(0.0)]
        }
        1 => {
            let r = (5.0 * c + 4.0 * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5 * (n2 + s2))
                * 0.125;
            let b = (5.0 * c + 4.0 * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5 * (w2 + e2))
                * 0.125;
            [r.max(0.0), c, b.max(0.0)]
        }
        2 => {
            let r = (5.0 * c + 4.0 * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5 * (w2 + e2))
                * 0.125;
            let b = (5.0 * c + 4.0 * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5 * (n2 + s2))
                * 0.125;
            [r.max(0.0), c, b.max(0.0)]
        }
        _ => {
            let g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125;
            let r = (6.0 * c + 2.0 * (nw + ne + sw + se) - 1.5 * (n2 + s2 + w2 + e2)) * 0.125;
            [r.max(0.0), g.max(0.0), c]
        }
    }
}

/// Piecewise highlight shoulder: 1:1 linear below `KNEE`, smooth roll-off above `KNEE`
/// towards 1.0. Applied on max(R, G, B) so saturated colors (like orange vests) keep their hue
/// instead of clipping Red at 1.0 and shifting yellow.
#[inline]
fn highlight_shoulder(v: f32) -> f32 {
    const KNEE: f32 = 0.62;
    if v <= KNEE {
        v
    } else {
        let over = v - KNEE;
        let head = 1.0 - KNEE;
        KNEE + head * (over / (over + head))
    }
}

/// Subtle filmic S-curve in sRGB space (10% strength): deepens true blacks without washing out
/// rich midtones.
#[inline]
fn filmic_contrast_srgb(x: f32) -> f32 {
    let v = x.clamp(0.0, 1.0);
    let s = v * v * (3.0 - 2.0 * v);
    (v + 0.10 * (s - v)).clamp(0.0, 1.0)
}

/// Conservative midtone exposure gain (1.0 ..= 1.45) to preserve rich saturated colors (orange,
/// skin) while lifting genuinely dark burst frames slightly.
fn estimate_exposure_gain(bayer: &[f32], width: usize, height: usize, cfa: i32) -> f32 {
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

    let target_count = (total * 55) / 100;
    let mut acc = 0u64;
    let mut p55_bin = 128usize;
    for (i, &c) in hist.iter().enumerate() {
        acc += c as u64;
        if acc >= target_count {
            p55_bin = i;
            break;
        }
    }

    let p55_srgb = (p55_bin as f32 + 0.5) / 255.0;
    if p55_srgb < 0.04 {
        return 1.45;
    }
    let p55_lin = p55_srgb.powf(2.2);
    const TARGET_LIN: f32 = 0.14;
    (TARGET_LIN / p55_lin).clamp(1.0, 1.45)
}

/// Core 16-bit FP16 Bayer RAW -> minimal natural RGBA_8888 renderer (v0.2.1).
///
/// Pipeline:
/// 1. FP16 -> f32 + lens-shading gain map + white-balance normalization
/// 2. Conservative midtone exposure gain (1.0..=1.45x, preserves rich color depth)
/// 3. Malvar-He-Cutler 5x5 edge-aware Bayer demosaic
/// 4. Camera RGB -> ProPhoto -> sRGB via exact 3x3 color matrices
/// 5. Sensor-clip white recovery (prevents magenta sun/highlight discs) + hue-preserving peak
///    channel shoulder (keeps orange/red hues saturated without yellow shift)
/// 6. sRGB OETF + gentle 10% filmic contrast + noise-gated 3x3 luma micro-sharpening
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

    let mut srgb_buf = vec![0.0f32; pixel_count * 3];
    let mut luma_buf = vec![0.0f32; pixel_count];

    const SAT_BOOST: f32 = 1.03;

    for y in 0..height {
        for x in 0..width {
            let ch = cfa_channel(cfa, x, y);
            let wb_rgb = demosaic_mhc(&bayer, width, height, x, y, ch);

            // Detect sensor-clipped highlights before CCM (prevents magenta sun discs)
            let wb_max = wb_rgb[0].max(wb_rgb[1]).max(wb_rgb[2]);
            let wb_min = wb_rgb[0].min(wb_rgb[1]).min(wb_rgb[2]);

            let cr = wb_rgb[0] * wp[0] * gain;
            let cg = wb_rgb[1] * wp[1] * gain;
            let cb = wb_rgb[2] * wp[2] * gain;

            let mut r = (ccm[0] * cr + ccm[1] * cg + ccm[2] * cb).max(0.0);
            let mut g = (ccm[3] * cr + ccm[4] * cg + ccm[5] * cb).max(0.0);
            let mut b = (ccm[6] * cr + ccm[7] * cg + ccm[8] * cb).max(0.0);

            // 1) White-rolloff for clipped extreme highlights (e.g. direct sun where G clips first)
            let lin_luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
            if lin_luma > 0.85 || (wb_max > 0.96 && wb_min > 0.55) {
                let luma_desat = ((lin_luma - 0.85) / 0.65).clamp(0.0, 1.0);
                let clip_desat = if wb_max > 0.96 && wb_min > 0.55 {
                    ((wb_max - 0.96) / 0.25).clamp(0.0, 1.0)
                } else {
                    0.0
                };
                let t = luma_desat.max(clip_desat);
                let w = lin_luma.max(wb_max * gain);
                r += (w - r) * t;
                g += (w - g) * t;
                b += (w - b) * t;
            }

            // 2) Hue-preserving peak-channel shoulder: compresses peak channel smoothly below 1.0
            // so saturated reds/oranges keep their true hue instead of clipping Red -> yellow.
            let max_c = r.max(g).max(b);
            if max_c > 0.62 {
                let mapped = highlight_shoulder(max_c);
                let scale = mapped / max_c;
                r *= scale;
                g *= scale;
                b *= scale;
            }

            let mut sr = filmic_contrast_srgb(srgb_oetf(r));
            let mut sg = filmic_contrast_srgb(srgb_oetf(g));
            let mut sb = filmic_contrast_srgb(srgb_oetf(b));

            let y_srgb = 0.299 * sr + 0.587 * sg + 0.114 * sb;
            sr = (y_srgb + (sr - y_srgb) * SAT_BOOST).clamp(0.0, 1.0);
            sg = (y_srgb + (sg - y_srgb) * SAT_BOOST).clamp(0.0, 1.0);
            sb = (y_srgb + (sb - y_srgb) * SAT_BOOST).clamp(0.0, 1.0);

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
            let delta = if abs_diff > NOISE_GATE {
                let gated = diff.signum() * (abs_diff - NOISE_GATE);
                (gated * SHARP_AMOUNT).clamp(-MAX_DELTA, MAX_DELTA)
            } else {
                0.0
            };

            let sr = ((srgb_buf[idx * 3] + delta).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            let sg = ((srgb_buf[idx * 3 + 1] + delta).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            let sb = ((srgb_buf[idx * 3 + 2] + delta).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;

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
    fn shoulder_is_identity_below_knee() {
        assert!((highlight_shoulder(0.0) - 0.0).abs() < 1e-6);
        assert!((highlight_shoulder(0.35) - 0.35).abs() < 1e-6);
        assert!((highlight_shoulder(0.62) - 0.62).abs() < 1e-6);
        let over = highlight_shoulder(2.0);
        assert!(over > 0.62 && over < 1.0);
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
            assert!(out[idx] > 95 && out[idx] < 155, "gray was {}", out[idx]);
        }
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
