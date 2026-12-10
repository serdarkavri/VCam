//! From sensor values to linear sRGB: lens shading, white balance and the colour matrix.

use crate::demosaic::Rgb;
use crate::parallel::{bands, threads};
use crate::raw::{quad_index, Plane, BLUE, GREEN, RED};

/// Android's lens shading map: gains on a grid over the full frame, four a point in the order
/// R, G on the red rows, G on the blue rows, B.
pub struct ShadingMap<'a> {
    pub gains: &'a [f32],
    pub columns: usize,
    pub rows: usize,
    /// Size of the frame the map covers, and where the plane lies in it (zoom crops).
    pub full_width: usize,
    pub full_height: usize,
    pub crop_x: usize,
    pub crop_y: usize,
}

impl ShadingMap<'_> {
    fn valid(&self) -> bool {
        self.columns >= 2 && self.rows >= 2 && self.gains.len() >= self.columns * self.rows * 4
    }

    /// The four gains of each quad position, for the pixel at full-frame (x, y).
    #[inline]
    fn gain(&self, channel: usize, x: usize, y: usize) -> f32 {
        let u = x as f32 * (self.columns - 1) as f32 / (self.full_width - 1).max(1) as f32;
        let v = y as f32 * (self.rows - 1) as f32 / (self.full_height - 1).max(1) as f32;
        let c0 = (u as usize).min(self.columns - 2);
        let r0 = (v as usize).min(self.rows - 2);
        let fu = u - c0 as f32;
        let fv = v - r0 as f32;
        let at = |c: usize, r: usize| self.gains[(r * self.columns + c) * 4 + channel];
        let top = at(c0, r0) * (1.0 - fu) + at(c0 + 1, r0) * fu;
        let bottom = at(c0, r0 + 1) * (1.0 - fu) + at(c0 + 1, r0 + 1) * fu;
        top * (1.0 - fv) + bottom * fv
    }
}

/// The shading map channel of each quad position.
fn shading_channels(plane: &Plane) -> [usize; 4] {
    let quad = plane.cfa.quad();
    let mut channels = [0; 4];
    for (i, channel) in channels.iter_mut().enumerate() {
        *channel = match quad[i] {
            RED => 0,
            BLUE => 3,
            // Green on the row of red is "G even" in Android's order
            _ if quad[(i & 2) + (1 - (i & 1))] == RED => 1,
            _ => 2,
        };
    }
    channels
}

/// White balance gains for a neutral point, the smallest 1, so a sample the sensor clipped stays
/// white once each colour is clipped at 1.
pub fn gains(neutral: [f32; 3]) -> [f32; 3] {
    let g = [1.0 / neutral[RED], 1.0 / neutral[GREEN], 1.0 / neutral[BLUE]];
    let smallest = g[0].min(g[1]).min(g[2]);
    g.map(|v| v / smallest)
}

/// White balance, clipping and lens shading, in place: shading after the clip, as a clipped
/// corner was as bright as the sensor goes there.
pub fn balance(plane: &mut Plane, gains: [f32; 3], shading: Option<&ShadingMap>) {
    let shading = shading.filter(|s| s.valid());
    let channels = shading_channels(plane);
    let quad = plane.cfa.quad();
    let width = plane.width;
    bands(&mut plane.data, width, threads(), |first_row, rows| {
        for (i, row) in rows.chunks_mut(width).enumerate() {
            let y = first_row + i;
            for (x, v) in row.iter_mut().enumerate() {
                let q = quad_index(x, y);
                let mut value = (*v * gains[quad[q]]).clamp(0.0, 1.0);
                if let Some(map) = shading {
                    value *= map.gain(channels[q], x + map.crop_x, y + map.crop_y);
                }
                *v = value;
            }
        }
    });
}

/// Applies a 3x3 matrix, row-major, to every pixel.
pub fn transform(rgb: &mut Rgb, matrix: [f32; 9]) {
    let m = matrix;
    let width = rgb.width;
    bands(&mut rgb.data, width * 3, threads(), |_, rows| {
        for px in rows.chunks_mut(3) {
            let (r, g, b) = (px[0], px[1], px[2]);
            px[0] = (m[0] * r + m[1] * g + m[2] * b).max(0.0);
            px[1] = (m[3] * r + m[4] * g + m[5] * b).max(0.0);
            px[2] = (m[6] * r + m[7] * g + m[8] * b).max(0.0);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::raw::Cfa;

    #[test]
    fn green_of_the_red_row_is_even() {
        let plane = Plane::new(2, 2, Cfa::Rggb);
        assert_eq!(shading_channels(&plane), [0, 1, 2, 3]);
        let plane = Plane::new(2, 2, Cfa::Grbg);
        assert_eq!(shading_channels(&plane), [1, 0, 3, 2]);
        let plane = Plane::new(2, 2, Cfa::Bggr);
        assert_eq!(shading_channels(&plane), [3, 2, 1, 0]);
    }
}
