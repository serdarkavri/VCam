//! Vcam Engine core. Pure Rust without dependencies, called from the engine's C++ JNI layer
//! through the C functions below.

pub mod awb;
pub mod demosaic;
pub mod merge;
pub mod parallel;
pub mod raw;
pub mod selftest;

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
