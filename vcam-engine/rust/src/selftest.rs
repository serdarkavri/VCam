//! A check the engine can run on any device: a synthetic burst with known content, light and
//! noise goes through the pipeline, and the result is measured against the truth.

use std::time::Instant;

use crate::awb::neutral_point;
use crate::merge::{Merger, Noise};
use crate::parallel::threads;
use crate::pipeline::{process, Params};
use crate::raw::{Cfa, Plane};

const WIDTH: usize = 1600;
const HEIGHT: usize = 1200;
const FRAMES: usize = 8;
/// The light the scene is lit by, as the sensor sees a white surface.
const LIGHT: [f32; 3] = [0.55, 1.0, 0.75];
const NOISE: Noise = Noise { scale: 0.004, offset: 0.00002 };

#[repr(C)]
#[derive(Default, Debug)]
pub struct Report {
    pub width: u32,
    pub height: u32,
    pub frames: u32,
    pub threads: u32,
    /// Peak signal to noise ratio of one frame and of the merge, in dB.
    pub single_psnr: f64,
    pub merged_psnr: f64,
    /// Largest error of the estimated light, R/G or B/G, in percent.
    pub white_balance_error: f64,
    pub merge_ms: f64,
    /// The whole pipeline on the burst as 10-bit RAW: merge, colour, tone, finish.
    pub pipeline_ms: f64,
    /// Whether the pipeline produced an image.
    pub pipeline_ok: u32,
}

/// xorshift64*: repeatable noise without a dependency.
struct Random(u64);

impl Random {
    fn next(&mut self) -> f32 {
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        ((self.0.wrapping_mul(0x2545_F491_4F6C_DD1D) >> 40) as f32 + 0.5) / (1u64 << 24) as f32
    }

    /// Standard normal, Box-Muller.
    fn gaussian(&mut self) -> f32 {
        let u = self.next();
        let v = self.next();
        (-2.0 * u.ln()).sqrt() * (std::f32::consts::TAU * v).cos()
    }
}

/// Smooth gradients, hard edges and fine texture in every colour, grey on average, so the light
/// is all a white balance estimate should find.
fn scene(x: f32, y: f32) -> [f32; 3] {
    let u = x / WIDTH as f32;
    let v = y / HEIGHT as f32;
    let mut rgb = [0.3 + 0.4 * u, 0.3 + 0.4 * v, 0.7 - 0.2 * u - 0.2 * v];
    // A checkerboard of patches in the middle, edges at every 64 pixels
    if (0.25..0.75).contains(&u) && (0.25..0.75).contains(&v) {
        let check = ((x as i32 / 64) + (y as i32 / 64)) & 1;
        let shade = if check == 0 { 0.8 } else { 0.1 };
        rgb = [shade; 3];
    }
    // Fine stripes for detail
    let texture = 0.06 * ((x * 0.7).sin() * (y * 0.45).cos());
    rgb.map(|c| (c + texture).clamp(0.0, 1.0))
}

fn mosaic(cfa: Cfa, dx: i32, dy: i32, noise: Option<(&mut Random, Noise)>) -> Plane {
    let mut plane = Plane::new(WIDTH, HEIGHT, cfa);
    let mut noise = noise;
    for y in 0..HEIGHT {
        for x in 0..WIDTH {
            let rgb = scene((x as i32 + dx) as f32, (y as i32 + dy) as f32);
            let c = cfa.color_at(x, y);
            let mut value = rgb[c] * LIGHT[c] * 0.9;
            if let Some((random, model)) = noise.as_mut() {
                let deviation = (model.scale * value + model.offset).sqrt();
                value += deviation * random.gaussian();
            }
            plane.data[y * WIDTH + x] = value;
        }
    }
    plane
}

fn psnr(a: &Plane, b: &Plane) -> f64 {
    // The outer 32 pixels are left out: frames shifted in from outside have no data there
    let mut sum = 0f64;
    let mut count = 0usize;
    for y in 32..a.height - 32 {
        for x in 32..a.width - 32 {
            let d = (a.at(x, y) - b.at(x, y)) as f64;
            sum += d * d;
            count += 1;
        }
    }
    10.0 * (1.0 / (sum / count as f64).max(1e-12)).log10()
}

pub fn run() -> Report {
    let cfa = Cfa::Rggb;
    let mut random = Random(0x5EED_CAFE_F00D_1234);
    let truth = mosaic(cfa, 0, 0, None);
    let reference = mosaic(cfa, 0, 0, Some((&mut random, NOISE)));
    let single_psnr = psnr(&reference, &truth);

    // A hand that drifts a few pixels between frames, in steps of whole quads
    let shifts = [(0, 0), (4, -2), (-6, 2), (2, 6), (-2, -4), (8, 0), (0, -8), (-4, 4)];
    let frames: Vec<Plane> = shifts[1..FRAMES]
        .iter()
        .map(|&(dx, dy)| mosaic(cfa, dx, dy, Some((&mut random, NOISE))))
        .collect();

    let started = Instant::now();
    let mut merger = Merger::new(reference, NOISE);
    for frame in &frames {
        merger.add(frame);
    }
    let merged = merger.finish();
    let merge_ms = started.elapsed().as_secs_f64() * 1000.0;

    let (pipeline_ms, pipeline_ok) = run_pipeline(&reference_raw(&truth, &mut random), &frames);

    let white_balance_error = match neutral_point(&truth, None) {
        Some(n) => {
            let expected = [LIGHT[0] / LIGHT[1], LIGHT[2] / LIGHT[1]];
            let errors = [(n[0] / expected[0] - 1.0).abs(), (n[2] / expected[1] - 1.0).abs()];
            errors[0].max(errors[1]) as f64 * 100.0
        }
        None => f64::NAN,
    };

    Report {
        width: WIDTH as u32,
        height: HEIGHT as u32,
        frames: FRAMES as u32,
        threads: threads() as u32,
        single_psnr,
        merged_psnr: psnr(&merged, &truth),
        white_balance_error,
        merge_ms,
        pipeline_ms,
        pipeline_ok: pipeline_ok as u32,
    }
}

const BLACK: f32 = 64.0;
const WHITE: f32 = 1023.0;

fn to_raw(plane: &Plane) -> Vec<u16> {
    plane.data.iter().map(|&v| (BLACK + v * (WHITE - BLACK)).round().clamp(0.0, WHITE) as u16).collect()
}

/// A fresh noisy reference: the merged one above was moved into the merger.
fn reference_raw(truth: &Plane, random: &mut Random) -> Vec<u16> {
    let mut plane = truth.clone();
    for v in plane.data.iter_mut() {
        *v += (NOISE.scale * *v + NOISE.offset).sqrt() * random.gaussian();
    }
    to_raw(&plane)
}

fn run_pipeline(reference: &[u16], others: &[Plane]) -> (f64, bool) {
    let raws: Vec<Vec<u16>> = others.iter().map(to_raw).collect();
    let mut frames: Vec<&[u16]> = vec![reference];
    frames.extend(raws.iter().map(|r| r.as_slice()));
    let params = Params {
        width: WIDTH as u32,
        height: HEIGHT as u32,
        cfa: 0,
        black: [BLACK; 4],
        white: WHITE,
        noise_scale: NOISE.scale,
        noise_offset: NOISE.offset,
        camera_neutral: LIGHT,
        own_white_balance: 1,
        color_matrix: [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0],
        shading: std::ptr::null(),
        shading_columns: 0,
        shading_rows: 0,
        full_width: WIDTH as u32,
        full_height: HEIGHT as u32,
        crop_x: 0,
        crop_y: 0,
        rotation: 90,
        mirror: 0,
        style: 0,
    };
    let mut out = vec![0u8; WIDTH * HEIGHT * 4];
    let started = Instant::now();
    let result = process(&params, &frames, &mut out, HEIGHT * 4);
    let ms = started.elapsed().as_secs_f64() * 1000.0;
    #[cfg(test)]
    if let Ok(path) = std::env::var("VCAM_DUMP") {
        // Binary PPM of the output, for a look at it
        let mut ppm = format!("P6 {HEIGHT} {WIDTH} 255\n").into_bytes();
        ppm.extend(out.chunks(4).flat_map(|p| p[..3].to_vec()));
        std::fs::write(path, ppm).unwrap();
    }
    // Grey patches of the scene come out grey
    let ok = result.is_ok() && {
        let px = |x: usize, y: usize| &out[(y * HEIGHT + x) * 4..(y * HEIGHT + x) * 4 + 3];
        // Output is rotated: source (WIDTH / 2 + 32, HEIGHT / 2 + 32) lies at (HEIGHT / 2 - 33, WIDTH / 2 + 32)
        let p = px(HEIGHT / 2 - 33, WIDTH / 2 + 32);
        let spread = p.iter().max().unwrap() - p.iter().min().unwrap();
        spread < 16
    };
    (ms, ok)
}

#[cfg(test)]
mod tests {
    #[test]
    fn merging_beats_one_frame() {
        let report = super::run();
        println!("{report:?}");
        assert!(report.merged_psnr > report.single_psnr + 3.0);
        assert!(report.white_balance_error < 10.0);
        assert_eq!(report.pipeline_ok, 1);
    }
}
