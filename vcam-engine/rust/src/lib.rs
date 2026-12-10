//! Vcam Engine core. Pure Rust without dependencies, called from the engine's C++ JNI layer
//! through the C functions below.

pub mod awb;
pub mod color;
pub mod demosaic;
pub mod finish;
pub mod merge;
pub mod parallel;
pub mod pipeline;
pub mod raw;
pub mod selftest;
pub mod tone;

use std::ffi::c_char;

/// The core's version, a static NUL-terminated string.
#[no_mangle]
pub extern "C" fn vcam_core_version() -> *const c_char {
    concat!(env!("CARGO_PKG_VERSION"), "\0").as_ptr().cast()
}

/// Runs the synthetic burst through the pipeline and fills [report]. Returns 0, or -1 for a
/// null report.
///
/// # Safety
/// [report] must point to a writable `VcamSelfTestReport`.
#[no_mangle]
pub unsafe extern "C" fn vcam_core_self_test(report: *mut selftest::Report) -> i32 {
    if report.is_null() {
        return -1;
    }
    *report = selftest::run();
    0
}

/// Develops a RAW burst into [out], RGBA 8888 rows of [stride] bytes: `height x width` pixels for
/// quarter turns, `width x height` otherwise. Returns 0, or a negative `pipeline::Error`.
///
/// # Safety
/// [params] and [report] must be valid; [frames] must hold [count] pointers to `width * height`
/// samples each; [out] must hold `stride` times the output height bytes; a non-null shading map
/// must hold `rows * columns * 4` floats.
#[no_mangle]
pub unsafe extern "C" fn vcam_process(
    params: *const pipeline::Params,
    frames: *const *const u16,
    count: u32,
    out: *mut u8,
    stride: u32,
    report: *mut pipeline::Report,
) -> i32 {
    if params.is_null() || frames.is_null() || out.is_null() || report.is_null() || count == 0 {
        return pipeline::Error::BadArguments as i32;
    }
    let params = &*params;
    let samples = params.width as usize * params.height as usize;
    let pointers = std::slice::from_raw_parts(frames, count as usize);
    if pointers.iter().any(|p| p.is_null()) {
        return pipeline::Error::BadArguments as i32;
    }
    let frames: Vec<&[u16]> =
        pointers.iter().map(|&p| std::slice::from_raw_parts(p, samples)).collect();
    let rotated = params.rotation % 180 == 90;
    let out_height = if rotated { params.width } else { params.height } as usize;
    let out = std::slice::from_raw_parts_mut(out, stride as usize * out_height);
    match pipeline::process(params, &frames, out, stride as usize) {
        Ok(r) => {
            *report = r;
            0
        }
        Err(e) => e as i32,
    }
}
