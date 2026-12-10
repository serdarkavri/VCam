//! Tone mapping: exposure, local contrast and the sRGB curve.
//!
//! The image splits into a base layer, the local mean of the log luminance from an edge-aware
//! (guided) filter, and the detail on top of it. Compressing the base towards the image's key
//! brings shadows up and highlights down without flattening texture or leaving halos at edges.

use crate::demosaic::Rgb;
use crate::parallel::{bands, threads};

/// Size reduction of the base layer's grid.
const GRID: usize = 4;
/// Guided filter radius as a share of the long side of the grid.
const RADIUS_SHARE: usize = 48;
/// Guided filter regulariser in stops squared: luminance steps of more than about half a stop
/// count as edges.
const EPSILON: f32 = 0.25;
/// Linear value where the highlight shoulder starts.
const SHOULDER: f32 = 0.6;

pub struct ToneLook {
    /// Middle grey the image's key (geometric mean) is brought to.
    pub key: f32,
    /// Most and least exposure change, in stops.
    pub max_gain: f32,
    pub min_gain: f32,
    /// Base layer contrast around the key, 1 for none.
    pub compression: f32,
    /// Detail layer gain.
    pub detail: f32,
    /// S-curve strength in sRGB, 0 for none.
    pub contrast: f32,
}

#[inline]
pub fn luminance(r: f32, g: f32, b: f32) -> f32 {
    0.2126 * r + 0.7152 * g + 0.0722 * b
}

/// Box blur of radius [r], separable, edges averaged over the pixels that exist.
pub fn box_blur(src: &[f32], width: usize, height: usize, r: usize) -> Vec<f32> {
    let mut tmp = vec![0f32; src.len()];
    bands(&mut tmp, width, threads(), |first_row, rows| {
        for (i, out) in rows.chunks_mut(width).enumerate() {
            let line = &src[(first_row + i) * width..(first_row + i + 1) * width];
            running_mean(line, width, r, out);
        }
    });
    // Columns: a running sum over whole rows, each band of rows with its own window
    let mut dst = vec![0f32; src.len()];
    bands(&mut dst, width, threads(), |first_row, rows| {
        let mut sum = vec![0f64; width];
        let mut lo = first_row.saturating_sub(r);
        let mut hi = lo;
        for (i, out) in rows.chunks_mut(width).enumerate() {
            let y = first_row + i;
            let want_hi = (y + r + 1).min(height);
            while hi < want_hi {
                for (s, &v) in sum.iter_mut().zip(&tmp[hi * width..(hi + 1) * width]) {
                    *s += v as f64;
                }
                hi += 1;
            }
            while lo < y.saturating_sub(r) {
                for (s, &v) in sum.iter_mut().zip(&tmp[lo * width..(lo + 1) * width]) {
                    *s -= v as f64;
                }
                lo += 1;
            }
            let scale = 1.0 / (hi - lo) as f64;
            for (o, &s) in out.iter_mut().zip(&sum) {
                *o = (s * scale) as f32;
            }
        }
    });
    dst
}

/// Mean over [i - r, i + r] of [src], edges over the samples that exist.
fn running_mean(src: &[f32], len: usize, r: usize, out: &mut [f32]) {
    let mut sum = 0f64;
    let mut count = 0usize;
    for &v in &src[..r.min(len)] {
        sum += v as f64;
        count += 1;
    }
    for i in 0..len {
        if i + r < len {
            sum += src[i + r] as f64;
            count += 1;
        }
        if i > r {
            sum -= src[i - r - 1] as f64;
            count -= 1;
        }
        out[i] = (sum / count as f64) as f32;
    }
}

/// Self-guided filter coefficients: the base layer is `a * I + b`, with a and b smoothed.
fn guided(input: &[f32], width: usize, height: usize, r: usize) -> (Vec<f32>, Vec<f32>) {
    let mean = box_blur(input, width, height, r);
    let squares: Vec<f32> = input.iter().map(|v| v * v).collect();
    let mean_sq = box_blur(&squares, width, height, r);
    let mut a = vec![0f32; input.len()];
    let mut b = vec![0f32; input.len()];
    for i in 0..input.len() {
        let variance = (mean_sq[i] - mean[i] * mean[i]).max(0.0);
        a[i] = variance / (variance + EPSILON);
        b[i] = mean[i] * (1.0 - a[i]);
    }
    (box_blur(&a, width, height, r), box_blur(&b, width, height, r))
}

/// Bilinear sample of a grid image at full-resolution pixel (x, y).
#[inline]
fn sample(grid: &[f32], gw: usize, gh: usize, x: usize, y: usize) -> f32 {
    let u = ((x as f32 + 0.5) / GRID as f32 - 0.5).clamp(0.0, (gw - 1) as f32);
    let v = ((y as f32 + 0.5) / GRID as f32 - 0.5).clamp(0.0, (gh - 1) as f32);
    let x0 = (u as usize).min(gw.saturating_sub(2));
    let y0 = (v as usize).min(gh.saturating_sub(2));
    let x1 = (x0 + 1).min(gw - 1);
    let y1 = (y0 + 1).min(gh - 1);
    let fx = u - x0 as f32;
    let fy = v - y0 as f32;
    let top = grid[y0 * gw + x0] * (1.0 - fx) + grid[y0 * gw + x1] * fx;
    let bottom = grid[y1 * gw + x0] * (1.0 - fx) + grid[y1 * gw + x1] * fx;
    top * (1.0 - fy) + bottom * fy
}

#[inline]
fn shoulder(y: f32) -> f32 {
    if y <= SHOULDER {
        y
    } else {
        let room = 1.0 - SHOULDER;
        SHOULDER + room * (1.0 - (-(y - SHOULDER) / room).exp())
    }
}

/// sRGB transfer function.
#[inline]
pub fn encode(v: f32) -> f32 {
    if v <= 0.003_130_8 {
        12.92 * v
    } else {
        1.055 * v.powf(1.0 / 2.4) - 0.055
    }
}

/// Tone maps linear sRGB in place to sRGB-encoded values in [0, 1]. Returns the exposure
/// change in stops.
pub fn map(rgb: &mut Rgb, look: &ToneLook) -> f32 {
    let width = rgb.width;
    let height = rgb.height;
    let gw = (width / GRID).max(2);
    let gh = (height / GRID).max(2);

    // Log luminance of each grid cell
    let mut grid = vec![0f32; gw * gh];
    bands(&mut grid, gw, threads(), |first_row, rows| {
        for (i, out) in rows.chunks_mut(gw).enumerate() {
            let gy = first_row + i;
            for (gx, cell) in out.iter_mut().enumerate() {
                let mut sum = 0.0;
                for y in gy * GRID..((gy + 1) * GRID).min(height) {
                    for x in gx * GRID..((gx + 1) * GRID).min(width) {
                        let p = &rgb.data[(y * width + x) * 3..];
                        sum += luminance(p[0], p[1], p[2]);
                    }
                }
                *cell = (sum / (GRID * GRID) as f32).max(1e-6).log2();
            }
        }
    });

    let key = grid.iter().map(|&v| v as f64).sum::<f64>() as f32 / grid.len() as f32;
    let gain = (look.key.log2() - key).clamp(look.min_gain, look.max_gain);
    let radius = (gw.max(gh) / RADIUS_SHARE).max(2);
    let (a, b) = guided(&grid, gw, gh, radius);

    bands(&mut rgb.data, width * 3, threads(), |first_row, rows| {
        for (i, row) in rows.chunks_mut(width * 3).enumerate() {
            let y = first_row + i;
            for (x, px) in row.chunks_mut(3).enumerate() {
                let lum = luminance(px[0], px[1], px[2]).max(1e-6);
                let log = lum.log2();
                let base = sample(&a, gw, gh, x, y) * log + sample(&b, gw, gh, x, y);
                let detail = log - base;
                let mapped = key + (base - key) * look.compression + gain + detail * look.detail;
                let out = shoulder(mapped.exp2());
                let ratio = out / lum;
                let mut c = [px[0] * ratio, px[1] * ratio, px[2] * ratio];
                // Too bright a colour for the display: towards white, keeping the luminance
                let brightest = c[0].max(c[1]).max(c[2]);
                if brightest > 1.0 {
                    let t = if out >= 1.0 { 0.0 } else { (1.0 - out) / (brightest - out) };
                    c = c.map(|v| out + (v - out) * t);
                }
                for (k, v) in c.iter().enumerate() {
                    let e = encode(v.clamp(0.0, 1.0));
                    // A gentle S-curve around the middle
                    px[k] = e + look.contrast * e * (1.0 - e) * (2.0 * e - 1.0);
                }
            }
        }
    });
    gain
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn box_blur_keeps_a_constant() {
        let img = vec![0.5f32; 37 * 23];
        let out = box_blur(&img, 37, 23, 4);
        assert!(out.iter().all(|v| (v - 0.5).abs() < 1e-6));
    }

    #[test]
    fn grey_stays_grey() {
        let mut rgb = Rgb { data: vec![0.18; 64 * 48 * 3], width: 64, height: 48 };
        let look = ToneLook {
            key: 0.18,
            max_gain: 2.0,
            min_gain: -1.0,
            compression: 0.7,
            detail: 1.1,
            contrast: 0.2,
        };
        map(&mut rgb, &look);
        let expected = encode(0.18);
        for px in rgb.data.chunks(3) {
            assert!((px[0] - px[1]).abs() < 1e-5 && (px[1] - px[2]).abs() < 1e-5);
            assert!((px[1] - expected).abs() < 0.02, "{} vs {expected}", px[1]);
        }
    }
}
