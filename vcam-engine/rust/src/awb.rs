//! White balance: the colour of the light, estimated from the RAW samples.

use crate::raw::{Plane, BLUE, GREEN, RED};

const NORM: f64 = 6.0;
const CLIPPED: f32 = 0.95;
const DARKEST: f32 = 0.002;
const FEWEST_SAMPLES: usize = 500;
/// How far the blue-amber axis moves from the camera's estimate to ours.
const TEMPERATURE_SHARE: f64 = 0.75;

/// The neutral point {R/G, 1, B/G}: what a white surface reads as under this light.
///
/// "Shades of gray": the 6-norm mean of each colour, which leans on the brighter parts of the
/// frame, where the light shows best. Clipped and nearly black quads are left out, and so is the
/// outer tenth of the frame, where lens shading tints the colour. With the camera's own estimate,
/// the green-magenta tint is ours whole and the blue-amber temperature three quarters ours, so a
/// warm light stays a little warm.
pub fn neutral_point(plane: &Plane, camera: Option<[f32; 3]>) -> Option<[f32; 3]> {
    let quad = plane.cfa.quad();
    let step = ((plane.width * plane.height / 4 / 40_000) as f64).sqrt().max(1.0) as usize * 2;
    let left = (plane.width / 10) & !1;
    let top = (plane.height / 10) & !1;
    let mut sums = [0f64; 3];
    let mut count = 0usize;
    let mut y = top;
    while y + 1 < plane.height - top {
        let mut x = left;
        while x + 1 < plane.width - left {
            let samples = [
                plane.at(x, y),
                plane.at(x + 1, y),
                plane.at(x, y + 1),
                plane.at(x + 1, y + 1),
            ];
            x += step;
            if samples.iter().any(|&s| s >= CLIPPED) {
                continue;
            }
            let mut rgb = [0f32; 3];
            for (i, &s) in samples.iter().enumerate() {
                rgb[quad[i]] += s.max(0.0);
            }
            rgb[GREEN] /= 2.0;
            if (rgb[RED] + 2.0 * rgb[GREEN] + rgb[BLUE]) / 4.0 < DARKEST {
                continue;
            }
            for c in 0..3 {
                sums[c] += (rgb[c] as f64).powf(NORM);
            }
            count += 1;
        }
        y += step;
    }
    if count < FEWEST_SAMPLES || sums.iter().any(|&s| s <= 0.0) {
        return None;
    }
    let green = sums[GREEN].powf(1.0 / NORM);
    let red = sums[RED].powf(1.0 / NORM) / green;
    let blue = sums[BLUE].powf(1.0 / NORM) / green;

    let tint = -(red.ln() + blue.ln()) / 2.0;
    let mut temperature = (blue.ln() - red.ln()) / 2.0;
    if let Some(camera) = camera.filter(|c| c.iter().all(|&v| v > 0.0)) {
        let camera_temperature =
            ((camera[2] / camera[1]).ln() as f64 - (camera[0] / camera[1]).ln() as f64) / 2.0;
        temperature = camera_temperature + TEMPERATURE_SHARE * (temperature - camera_temperature);
    }
    let r = (-tint - temperature).exp().clamp(0.2, 5.0) as f32;
    let b = (-tint + temperature).exp().clamp(0.2, 5.0) as f32;
    Some([r, 1.0, b])
}
