//! Last steps on the sRGB image: chroma noise, sharpening, rotation and 8-bit output.

use crate::demosaic::Rgb;
use crate::parallel::{bands, threads};
use crate::tone::box_blur;

pub struct FinishLook {
    /// Box radius of the chroma smoothing at half resolution, applied twice. 0 for none.
    pub chroma_radius: usize,
    /// Share of the smoothed chroma in the result.
    pub chroma_strength: f32,
    /// Unsharp mask amount on luminance.
    pub sharpen: f32,
    /// Luminance differences below this are noise and left alone.
    pub sharpen_threshold: f32,
}

/// Where the output pixel comes from: rotation clockwise in degrees, then a horizontal mirror.
#[derive(Clone, Copy)]
pub struct Orientation {
    pub rotation: u32,
    pub mirror: bool,
}

impl Orientation {
    pub fn output_size(self, width: usize, height: usize) -> (usize, usize) {
        if self.rotation % 180 == 90 {
            (height, width)
        } else {
            (width, height)
        }
    }

    /// The source pixel of output pixel (ox, oy).
    #[inline]
    fn source(self, ox: usize, oy: usize, width: usize, height: usize) -> (usize, usize) {
        let (out_width, _) = self.output_size(width, height);
        let ox = if self.mirror { out_width - 1 - ox } else { ox };
        match self.rotation {
            90 => (oy, height - 1 - ox),
            180 => (width - 1 - ox, height - 1 - oy),
            270 => (width - 1 - oy, ox),
            _ => (ox, oy),
        }
    }
}

/// Writes [rgb] (sRGB-encoded) as RGBA 8888 rows of [stride] bytes into [out], oriented.
pub fn render(rgb: &Rgb, look: &FinishLook, orientation: Orientation, out: &mut [u8], stride: usize) {
    let width = rgb.width;
    let height = rgb.height;

    // Luma and the two colour differences
    let mut luma = vec![0f32; width * height];
    bands(&mut luma, width, threads(), |first_row, rows| {
        for (i, row) in rows.chunks_mut(width).enumerate() {
            let src = &rgb.data[(first_row + i) * width * 3..];
            for (x, l) in row.iter_mut().enumerate() {
                *l = 0.299 * src[x * 3] + 0.587 * src[x * 3 + 1] + 0.114 * src[x * 3 + 2];
            }
        }
    });

    // Chroma at half resolution, smoothed
    let hw = width.div_ceil(2);
    let hh = height.div_ceil(2);
    let mut cb = vec![0f32; hw * hh];
    let mut cr = vec![0f32; hw * hh];
    for hy in 0..hh {
        for hx in 0..hw {
            let mut sums = [0f32; 2];
            let mut n = 0.0;
            for y in 2 * hy..(2 * hy + 2).min(height) {
                for x in 2 * hx..(2 * hx + 2).min(width) {
                    let p = &rgb.data[(y * width + x) * 3..];
                    let l = luma[y * width + x];
                    sums[0] += p[2] - l;
                    sums[1] += p[0] - l;
                    n += 1.0;
                }
            }
            cb[hy * hw + hx] = sums[0] / n;
            cr[hy * hw + hx] = sums[1] / n;
        }
    }
    if look.chroma_radius > 0 {
        for _ in 0..2 {
            cb = box_blur(&cb, hw, hh, look.chroma_radius);
            cr = box_blur(&cr, hw, hh, look.chroma_radius);
        }
    }

    let (out_width, out_height) = orientation.output_size(width, height);
    let out = &mut out[..stride * out_height];
    bands(out, stride, threads(), |first_row, rows| {
        for (i, row) in rows.chunks_mut(stride).enumerate() {
            let oy = first_row + i;
            for ox in 0..out_width {
                let (x, y) = orientation.source(ox, oy, width, height);
                let p = &rgb.data[(y * width + x) * 3..];
                let l = luma[y * width + x];

                // Unsharp mask with a 3x3 binomial blur, small differences left as they are
                let mut blur = 0.0;
                for (dy, wy) in [(-1i32, 1.0f32), (0, 2.0), (1, 1.0)] {
                    let yy = (y as i32 + dy).clamp(0, height as i32 - 1) as usize;
                    for (dx, wx) in [(-1i32, 1.0f32), (0, 2.0), (1, 1.0)] {
                        let xx = (x as i32 + dx).clamp(0, width as i32 - 1) as usize;
                        blur += wx * wy * luma[yy * width + xx];
                    }
                }
                let detail = l - blur / 16.0;
                let t = look.sharpen_threshold;
                let weight = ((detail.abs() - t) / t.max(1e-6)).clamp(0.0, 1.0);
                let sharp = l + look.sharpen * detail * weight;

                let s = look.chroma_strength;
                let (hx, hy) = (x / 2, y / 2);
                let blue = (p[2] - l) * (1.0 - s) + cb[hy * hw + hx] * s;
                let red = (p[0] - l) * (1.0 - s) + cr[hy * hw + hx] * s;
                let r = sharp + red;
                let b = sharp + blue;
                let g = (sharp - 0.299 * r - 0.114 * b) / 0.587;

                let px = &mut row[ox * 4..ox * 4 + 4];
                px[0] = to_byte(r);
                px[1] = to_byte(g);
                px[2] = to_byte(b);
                px[3] = 255;
            }
        }
    });
}

#[inline]
fn to_byte(v: f32) -> u8 {
    (v.clamp(0.0, 1.0) * 255.0 + 0.5) as u8
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn orientation_covers_every_pixel_once() {
        let (w, h) = (5usize, 3usize);
        for rotation in [0, 90, 180, 270] {
            for mirror in [false, true] {
                let o = Orientation { rotation, mirror };
                let (ow, oh) = o.output_size(w, h);
                let mut seen = vec![false; w * h];
                for oy in 0..oh {
                    for ox in 0..ow {
                        let (x, y) = o.source(ox, oy, w, h);
                        assert!(!seen[y * w + x]);
                        seen[y * w + x] = true;
                    }
                }
                assert!(seen.iter().all(|&s| s));
            }
        }
    }

    #[test]
    fn quarter_turn_is_clockwise() {
        // The top left source pixel ends up top right
        let o = Orientation { rotation: 90, mirror: false };
        assert_eq!(o.source(2, 0, 5, 3), (0, 0));
    }
}
