// C interface of the Rust core (vcam-engine/rust/src/lib.rs). Keep the structs in step with
// their #[repr(C)] counterparts.
#pragma once

#include <stddef.h>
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
    double pipeline_ms;
    uint32_t pipeline_ok;
} VcamSelfTestReport;

// pipeline::Params
typedef struct {
    uint32_t width;
    uint32_t height;
    int32_t cfa;
    float black[4];
    float white;
    float noise_scale;
    float noise_offset;
    float camera_neutral[3];
    uint32_t own_white_balance;
    float color_matrix[9];
    const float *shading;
    uint32_t shading_columns;
    uint32_t shading_rows;
    uint32_t full_width;
    uint32_t full_height;
    uint32_t crop_x;
    uint32_t crop_y;
    uint32_t rotation;
    uint32_t mirror;
    uint32_t style;
} VcamParams;

// pipeline::Report
typedef struct {
    uint32_t frames;
    uint32_t reference;
    float neutral[3];
    float exposure_stops;
    double merge_ms;
    double develop_ms;
} VcamReport;

const char *vcam_core_version(void);
int32_t vcam_core_self_test(VcamSelfTestReport *report);
// pipeline::Merged, opaque
typedef struct VcamMerged VcamMerged;

// 0, -1 for bad arguments, -2 for a sensor that is not Bayer. The frames may be freed after.
int32_t vcam_merge(const VcamParams *params, const uint16_t *const *frames, uint32_t count,
                   VcamMerged **merged);
// The merged mosaic, black at 0 and white at 1, for tests. 0, or -1 if len is not its size.
int32_t vcam_merged_samples(const VcamMerged *merged, float *out, size_t len);
// Frees merged whatever the result. 0, or -1 for bad arguments.
int32_t vcam_develop(const VcamParams *params, VcamMerged *merged, uint8_t *out, uint32_t stride,
                     VcamReport *report);

#ifdef __cplusplus
}
#endif
