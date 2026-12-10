// A burst with known truth: texture and edges, a shaking hand, a moving object, sensor noise.
#pragma once

#include <stdint.h>

#include <string>
#include <vector>

#include "engine.h"

namespace vcamplus {

struct Scenario {
    int width = 1600;
    int height = 1200;
    int frames = 8;
    // Light on the sensor as a share of the white level
    float exposure = 0.8f;
    float noiseScale = 0.004f;
    float noiseOffset = 0.00002f;
};

enum class Region { kAll, kStill, kMoving };

struct Synthetic {
    std::vector<std::vector<uint16_t>> frames;
    std::vector<const uint16_t *> pointers;
    // The noise free mosaic of the first three frames, which any engine takes its reference from
    std::vector<float> truth;
    // Where the object passes in any frame
    std::vector<uint8_t> moving;
    VcamParams params{};
};

Synthetic synthesize(const Scenario &scenario);

// Peak signal to noise ratio in dB of a merged mosaic, the outer 32 pixels left out
double psnr(const float *mosaic, const Synthetic &burst, Region region);

// Merges and develops a synthetic burst; the lines of a report
std::string selfTest();

}  // namespace vcamplus
