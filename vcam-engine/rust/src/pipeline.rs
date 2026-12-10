//! A RAW burst in, a finished photo out.

use std::time::Instant;

use crate::awb::neutral_point;
use crate::color::{balance, gains, transform, ShadingMap};
use crate::demosaic::malvar;
use crate::finish::{render, FinishLook, Orientation};
use crate::merge::{Merger, Noise};
use crate::raw::{Cfa, Plane, RawFrame};
use crate::tone::{map, ToneLook};

/// How the burst was shot and how to develop it. Mirrored by `VcamParams` in vcam_core.h.
#[repr(C)]
pub struct Params {
    pub width: u32,
    pub height: u32,
    /// Android's SENSOR_INFO_COLOR_FILTER_ARRANGEMENT, Bayer only.
    pub cfa: i32,
    /// Black level of each quad position, row by row.
    pub black: [f32; 4],
    pub white: f32,
    /// Variance of a normalised sample: scale * signal + offset.
    pub noise_scale: f32,
    pub noise_offset: f32,
    /// What white reads as, {R/G, 1, B/G}, from the camera. Zeros if unknown.
    pub camera_neutral: [f32; 3],
    /// Estimate the light from the frames instead of trusting the camera.
    pub own_white_balance: u32,
    /// White balanced camera RGB to linear sRGB, row-major. Zeros for none.
    pub color_matrix: [f32; 9],
    /// Lens shading map, rows x columns x 4 gains, or null.
    pub shading: *const f32,
    pub shading_columns: u32,
    pub shading_rows: u32,
    /// The full frame the map covers and where the frames were cropped from it.
    pub full_width: u32,
    pub full_height: u32,
    pub crop_x: u32,
    pub crop_y: u32,
    /// Clockwise degrees, then a horizontal mirror if non-zero.
    pub rotation: u32,
    pub mirror: u32,
    /// 0 photo, 1 night.
    pub style: u32,
}

#[repr(C)]
#[derive(Default, Debug)]
pub struct Report {
    pub frames: u32,
    pub reference: u32,
    pub neutral: [f32; 3],
    pub exposure_stops: f32,
    pub merge_ms: f64,
    pub develop_ms: f64,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Error {
    BadArguments = -1,
    UnsupportedSensor = -2,
}

struct Look {
    tone: ToneLook,
    finish: FinishLook,
}

fn look(style: u32) -> Look {
    if style == 1 {
        // Night: keep it a night, lift the shadows, go easy on the noise
        Look {
            tone: ToneLook {
                key: 0.11,
                max_gain: 3.0,
                min_gain: -1.0,
                compression: 0.65,
                detail: 1.0,
                contrast: 0.15,
            },
            finish: FinishLook {
                chroma_radius: 3,
                chroma_strength: 1.0,
                sharpen: 0.45,
                sharpen_threshold: 0.012,
            },
        }
    } else {
        Look {
            tone: ToneLook {
                key: 0.18,
                max_gain: 1.5,
                min_gain: -1.0,
                compression: 0.8,
                detail: 1.1,
                contrast: 0.25,
            },
            finish: FinishLook {
                chroma_radius: 1,
                chroma_strength: 0.8,
                sharpen: 0.7,
                sharpen_threshold: 0.006,
            },
        }
    }
}

/// Mean gradient of a frame's quad sums, every other quad: the sharpest of the first frames is
/// the one the hand moved least during.
fn sharpness(frame: &RawFrame) -> f64 {
    let w = frame.width;
    let quad = |x: usize, y: usize| -> f32 {
        let i = 2 * y * w + 2 * x;
        let d = frame.data;
        d[i] as f32 + d[i + 1] as f32 + d[i + w] as f32 + d[i + w + 1] as f32
    };
    let mut sum = 0f64;
    for y in (0..frame.height / 2 - 1).step_by(2) {
        for x in (0..w / 2 - 1).step_by(2) {
            let v = quad(x, y);
            sum += ((quad(x + 1, y) - v).abs() + (quad(x, y + 1) - v).abs()) as f64;
        }
    }
    sum
}

/// Frames considered for the reference.
const REFERENCE_CANDIDATES: usize = 3;

/// A merged burst waiting to be developed.
pub struct Merged {
    plane: Plane,
    frames: u32,
    reference: u32,
    merge_ms: f64,
}

impl Merged {
    /// The merged mosaic, black at 0 and white at 1.
    pub fn samples(&self) -> &[f32] {
        &self.plane.data
    }
}

/// Develops [frames] into [out], RGBA 8888 rows of [stride] bytes, oriented as asked. The
/// output is `height x width` for quarter turns.
pub fn process(
    params: &Params,
    frames: &[&[u16]],
    out: &mut [u8],
    stride: usize,
) -> Result<Report, Error> {
    let merged = merge(params, frames)?;
    develop(params, merged, out, stride)
}

/// Aligns and merges [frames]. They are no longer needed once this returns.
pub fn merge(params: &Params, frames: &[&[u16]]) -> Result<Merged, Error> {
    let width = params.width as usize;
    let height = params.height as usize;
    let cfa = Cfa::from_android(params.cfa).ok_or(Error::UnsupportedSensor)?;
    if frames.is_empty()
        || width < 16
        || height < 16
        || !width.is_multiple_of(2)
        || !height.is_multiple_of(2)
        || frames.iter().any(|f| f.len() < width * height)
    {
        return Err(Error::BadArguments);
    }

    fn frame<'a>(data: &'a [u16], params: &Params, cfa: Cfa) -> RawFrame<'a> {
        RawFrame {
            data,
            width: params.width as usize,
            height: params.height as usize,
            cfa,
            black: params.black,
            white: params.white,
        }
    }
    let raw = |data| frame(data, params, cfa);
    let started = Instant::now();
    let scores: Vec<f64> = frames[..frames.len().min(REFERENCE_CANDIDATES)]
        .iter()
        .map(|f| sharpness(&raw(f)))
        .collect();
    let reference = (0..scores.len()).max_by(|&a, &b| scores[a].total_cmp(&scores[b])).unwrap_or(0);
    let noise = Noise { scale: params.noise_scale.max(1e-7), offset: params.noise_offset.max(1e-9) };
    let mut merger = Merger::new(raw(frames[reference]).normalized(), noise);
    let mut scratch = Plane::new(width, height, cfa);
    for (i, frame) in frames.iter().enumerate() {
        if i != reference {
            raw(frame).normalize_into(&mut scratch);
            merger.add(&scratch);
        }
    }
    Ok(Merged {
        plane: merger.finish(),
        frames: frames.len() as u32,
        reference: reference as u32,
        merge_ms: started.elapsed().as_secs_f64() * 1000.0,
    })
}

/// White balance, colour, tone and finish of a merged burst into [out], as [process].
pub fn develop(
    params: &Params,
    merged: Merged,
    out: &mut [u8],
    stride: usize,
) -> Result<Report, Error> {
    let width = merged.plane.width;
    let height = merged.plane.height;
    let orientation = Orientation { rotation: params.rotation % 360, mirror: params.mirror != 0 };
    let (out_width, out_height) = orientation.output_size(width, height);
    if stride < out_width * 4 || out.len() < stride * out_height {
        return Err(Error::BadArguments);
    }
    let Merged { plane: mut merged, frames, reference, merge_ms } = merged;

    let started = Instant::now();
    let camera = Some(params.camera_neutral).filter(|n| n.iter().all(|&v| v > 0.0));
    let neutral = if params.own_white_balance != 0 || camera.is_none() {
        neutral_point(&merged, camera).or(camera).unwrap_or([1.0; 3])
    } else {
        camera.unwrap_or([1.0; 3])
    };
    let shading = (!params.shading.is_null()).then(|| {
        let columns = params.shading_columns as usize;
        let rows = params.shading_rows as usize;
        ShadingMap {
            // Safety: the caller passes rows x columns x 4 floats with a non-null pointer
            gains: unsafe { std::slice::from_raw_parts(params.shading, columns * rows * 4) },
            columns,
            rows,
            full_width: (params.full_width as usize).max(width),
            full_height: (params.full_height as usize).max(height),
            crop_x: params.crop_x as usize,
            crop_y: params.crop_y as usize,
        }
    });
    balance(&mut merged, gains(neutral), shading.as_ref());
    let mut rgb = malvar(&merged);
    drop(merged);
    let matrix = params.color_matrix;
    if matrix.iter().any(|&v| v != 0.0) {
        transform(&mut rgb, matrix);
    }
    let look = look(params.style);
    let exposure_stops = map(&mut rgb, &look.tone);
    render(&rgb, &look.finish, orientation, out, stride);

    Ok(Report {
        frames,
        reference,
        neutral,
        exposure_stops,
        merge_ms,
        develop_ms: started.elapsed().as_secs_f64() * 1000.0,
    })
}
