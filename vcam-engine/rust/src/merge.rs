//! Align and merge a burst of Bayer frames into one cleaner frame.
//!
//! The frames are aligned in tiles on a quarter-resolution image made of the mean of each 2x2
//! quad, coarse to fine, so a hand that moved during the burst does not blur the merge. Each
//! frame then adds to the reference wherever it agrees with it, weighted by how far the
//! difference is from what sensor noise alone explains: moving things and misaligned edges keep
//! the reference's pixels instead of ghosting.

use crate::parallel::{bands, threads};
use crate::raw::Plane;

/// Variance of a normalised sample: `scale * signal + offset` (Android's SENSOR_NOISE_PROFILE).
#[derive(Clone, Copy, Debug)]
pub struct Noise {
    pub scale: f32,
    pub offset: f32,
}

/// Tile edge at quarter resolution, 32 RAW pixels.
const TILE: usize = 16;
/// Coarse level: quarter resolution reduced this much again.
const COARSE: usize = 4;
/// Coarse search radius around the global shift, in coarse pixels (16 quarter-resolution, 32 RAW
/// pixels).
const COARSE_RADIUS: i32 = 4;
/// Coarsest level, for the shift of the whole frame: the coarse level reduced this much again.
const TINY: usize = 4;
/// Global search radius, in tiny pixels (256 RAW pixels).
const GLOBAL_RADIUS: i32 = 8;
/// Fine search radius around the coarse shift, in quarter-resolution pixels.
const FINE_RADIUS: i32 = 2;
/// How many noise deviations a difference may reach before a frame's weight drops off.
const ROBUSTNESS: f32 = 2.5;

/// A single-channel image.
#[derive(Clone)]
pub struct Img {
    pub data: Vec<f32>,
    pub width: usize,
    pub height: usize,
}

impl Img {
    #[inline]
    fn clamped(&self, x: i32, y: i32) -> f32 {
        let x = x.clamp(0, self.width as i32 - 1) as usize;
        let y = y.clamp(0, self.height as i32 - 1) as usize;
        self.data[y * self.width + x]
    }
}

/// The mean of each 2x2 quad.
pub fn quarter(plane: &Plane) -> Img {
    let width = plane.width / 2;
    let height = plane.height / 2;
    let mut data = vec![0f32; width * height];
    for (y, row) in data.chunks_mut(width).enumerate() {
        let top = &plane.data[2 * y * plane.width..];
        let bottom = &plane.data[(2 * y + 1) * plane.width..];
        for (x, out) in row.iter_mut().enumerate() {
            *out = (top[2 * x] + top[2 * x + 1] + bottom[2 * x] + bottom[2 * x + 1]) * 0.25;
        }
    }
    Img { data, width, height }
}

fn downsample(img: &Img, factor: usize) -> Img {
    let width = img.width / factor;
    let height = img.height / factor;
    let mut data = vec![0f32; width * height];
    let scale = 1.0 / (factor * factor) as f32;
    for (y, row) in data.chunks_mut(width).enumerate() {
        for (x, out) in row.iter_mut().enumerate() {
            let mut sum = 0.0;
            for dy in 0..factor {
                let line = &img.data[(y * factor + dy) * img.width + x * factor..];
                sum += line[..factor].iter().sum::<f32>();
            }
            *out = sum * scale;
        }
    }
    Img { data, width, height }
}

fn sad(reference: &Img, alt: &Img, x0: usize, y0: usize, size: usize, dx: i32, dy: i32) -> f32 {
    let mut sum = 0.0;
    for y in y0..(y0 + size).min(reference.height) {
        for x in x0..(x0 + size).min(reference.width) {
            let a = reference.data[y * reference.width + x];
            let b = alt.clamped(x as i32 + dx, y as i32 + dy);
            sum += (a - b).abs();
        }
    }
    sum
}

fn best_shift(
    reference: &Img,
    alt: &Img,
    x0: usize,
    y0: usize,
    size: usize,
    center: (i32, i32),
    radius: i32,
) -> (i32, i32) {
    let mut best = center;
    let mut best_sad = f32::MAX;
    for dy in center.1 - radius..=center.1 + radius {
        for dx in center.0 - radius..=center.0 + radius {
            let value = sad(reference, alt, x0, y0, size, dx, dy);
            // Ties go to the smaller shift, so flat areas stay put
            if value < best_sad
                || value == best_sad && dx.abs() + dy.abs() < best.0.abs() + best.1.abs()
            {
                best_sad = value;
                best = (dx, dy);
            }
        }
    }
    best
}

/// Builds the merge one frame at a time, so only the reference and one frame are in memory.
pub struct Merger {
    reference: Plane,
    ref_quarter: Img,
    ref_coarse: Img,
    ref_tiny: Img,
    sum: Vec<f32>,
    // One per quad: the four samples of a quad always move together
    weight: Vec<f32>,
    noise: Noise,
    pub frames: usize,
}

impl Merger {
    pub fn new(reference: Plane, noise: Noise) -> Merger {
        let ref_quarter = quarter(&reference);
        let ref_coarse = downsample(&ref_quarter, COARSE);
        let ref_tiny = downsample(&ref_coarse, TINY);
        let sum = reference.data.clone();
        let weight = vec![1f32; ref_quarter.data.len()];
        Merger { reference, ref_quarter, ref_coarse, ref_tiny, sum, weight, noise, frames: 1 }
    }

    /// Tile shifts of [alt] against the reference, in quarter-resolution pixels.
    pub fn align(&self, alt: &Img) -> Vec<(i32, i32)> {
        let alt_coarse = downsample(alt, COARSE);
        // A hand that moved between frames moves the whole frame first
        let alt_tiny = downsample(&alt_coarse, TINY);
        let size = self.ref_tiny.width.max(self.ref_tiny.height);
        let global = best_shift(&self.ref_tiny, &alt_tiny, 0, 0, size, (0, 0), GLOBAL_RADIUS);
        let global = (global.0 * TINY as i32, global.1 * TINY as i32);
        let tiles_x = self.ref_quarter.width.div_ceil(TILE);
        let tiles_y = self.ref_quarter.height.div_ceil(TILE);
        let mut shifts = vec![(0i32, 0i32); tiles_x * tiles_y];
        let coarse_tile = TILE * 2 / COARSE;
        bands(&mut shifts, tiles_x, threads(), |first_row, rows| {
            for (i, row) in rows.chunks_mut(tiles_x).enumerate() {
                let ty = first_row + i;
                for (tx, shift) in row.iter_mut().enumerate() {
                    // The coarse tile is twice the fine tile's size around the same centre
                    let cx = (tx * TILE / COARSE).saturating_sub(coarse_tile / 4);
                    let cy = (ty * TILE / COARSE).saturating_sub(coarse_tile / 4);
                    let coarse = best_shift(
                        &self.ref_coarse,
                        &alt_coarse,
                        cx,
                        cy,
                        coarse_tile,
                        global,
                        COARSE_RADIUS,
                    );
                    let center = (coarse.0 * COARSE as i32, coarse.1 * COARSE as i32);
                    *shift = best_shift(
                        &self.ref_quarter,
                        alt,
                        tx * TILE,
                        ty * TILE,
                        TILE,
                        center,
                        FINE_RADIUS,
                    );
                }
            }
        });
        shifts
    }

    /// Aligns [frame] and adds it where it agrees with the reference.
    pub fn add(&mut self, frame: &Plane) {
        let alt = quarter(frame);
        let shifts = self.align(&alt);
        let tiles_x = self.ref_quarter.width.div_ceil(TILE);
        let quarter_width = self.ref_quarter.width;
        let width = self.reference.width;
        let height = self.reference.height;
        let noise = self.noise;
        let reference = &self.ref_quarter;

        let per = (self.weight.len() / quarter_width).div_ceil(threads()).max(1);
        let weight_bands = self.weight.chunks_mut(per * quarter_width);
        let sum_bands = self.sum.chunks_mut(per * 2 * width);
        std::thread::scope(|scope| {
            for (band, (weights, sums)) in weight_bands.zip(sum_bands).enumerate() {
                let shifts = &shifts;
                let alt = &alt;
                scope.spawn(move || {
                    let rows = weights.chunks_mut(quarter_width).zip(sums.chunks_mut(2 * width));
                    for (i, (weight_row, sum_row)) in rows.enumerate() {
                        let qy = band * per + i;
                        for qx in 0..quarter_width {
                            let (dx, dy) = shifts[(qy / TILE) * tiles_x + qx / TILE];
                            // Signed mean difference over 3x3 quads: noise averages out, a
                            // moved or misaligned subject does not
                            let mut diff = 0.0;
                            for oy in -1i32..=1 {
                                for ox in -1i32..=1 {
                                    let x = qx as i32 + ox;
                                    let y = qy as i32 + oy;
                                    diff += alt.clamped(x + dx, y + dy) - reference.clamped(x, y);
                                }
                            }
                            let diff = (diff / 9.0).abs();
                            let signal = reference.data[qy * quarter_width + qx].max(0.0);
                            let variance = (noise.scale * signal + noise.offset) * 0.25;
                            let deviation = (2.0 * variance / 9.0).sqrt().max(1e-6);
                            let r = diff / (ROBUSTNESS * deviation);
                            let w = 1.0 / (1.0 + r * r);
                            weight_row[qx] += w;
                            if w < 1e-3 {
                                continue;
                            }
                            for py in 0..2 {
                                for px in 0..2 {
                                    let x = (2 * qx + px) as i32 + 2 * dx;
                                    let y = (2 * qy + py) as i32 + 2 * dy;
                                    // Out of the frame: the nearest sample of the same colour
                                    let x = same_parity_clamp(x, width);
                                    let y = same_parity_clamp(y, height);
                                    sum_row[py * width + 2 * qx + px] +=
                                        w * frame.data[y * width + x];
                                }
                            }
                        }
                    }
                });
            }
        });
        self.frames += 1;
    }

    /// The merged frame.
    pub fn finish(self) -> Plane {
        let mut merged = self.reference;
        let width = merged.width;
        let quarter_width = width / 2;
        for (y, row) in merged.data.chunks_mut(width).enumerate() {
            let sums = &self.sum[y * width..(y + 1) * width];
            let weights = &self.weight[(y / 2) * quarter_width..];
            for (x, out) in row.iter_mut().enumerate() {
                *out = sums[x] / weights[x / 2];
            }
        }
        merged
    }
}

#[inline]
fn same_parity_clamp(v: i32, size: usize) -> usize {
    let size = size as i32;
    if v < 0 {
        (v & 1) as usize
    } else if v >= size {
        (size - 2 + (v & 1)) as usize
    } else {
        v as usize
    }
}
