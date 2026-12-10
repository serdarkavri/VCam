// VCam Engine+: a RAW burst to a finished photo, in plain C++ without Android dependencies.
//
// Alignment and the frequency domain merge follow Hasinoff et al., "Burst photography for high
// dynamic range and low-light imaging on mobile cameras" (HDR+), SIGGRAPH Asia 2016.
#pragma once

#include <stdint.h>

#include <vector>

#include "../vcam_core.h"

namespace vcamplus {

// A merged and denoised Bayer mosaic, black at 0 and white at 1
struct Merged {
    std::vector<float> mosaic;
    int width = 0;
    int height = 0;
    int frames = 0;
    int reference = 0;
    double mergeMs = 0;
};

// False for bad parameters. The frames are not needed once this returns.
bool merge(const VcamParams &params, const uint16_t *const *frames, int count, Merged &out);

// Colour, tone and finish into RGBA 8888 rows of stride bytes, rotated and mirrored as params
// say. Consumes the merged mosaic. False for bad parameters.
bool finish(const VcamParams &params, Merged &merged, uint8_t *out, uint32_t stride,
            VcamReport &report);

}  // namespace vcamplus
