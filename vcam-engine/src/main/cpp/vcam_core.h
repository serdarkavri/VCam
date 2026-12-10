// C interface of the Rust core (vcam-engine/rust/src/lib.rs). Keep the structs in step with
// their #[repr(C)] counterparts.
#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// selftest::Report
typedef struct {
    uint32_t width;
    uint32_t height;
    uint32_t frames;
    uint32_t threads;
    double single_psnr;
    double merged_psnr;
    double white_balance_error;
    double merge_ms;
    double demosaic_ms;
} VcamSelfTestReport;

const char *vcam_core_version(void);
int32_t vcam_core_self_test(VcamSelfTestReport *report);

#ifdef __cplusplus
}
#endif
