// Coarse to fine tile alignment on a gray pyramid.
#pragma once

#include <stdint.h>

#include <vector>

namespace vcamplus {

struct Gray {
    std::vector<float> data;
    int width = 0;
    int height = 0;
    float at(int x, int y) const { return data[static_cast<size_t>(y) * width + x]; }
};

// The pyramid: the mean of each 2x2 quad, then two reductions by four
struct Pyramid {
    Gray level[3];
};

Pyramid buildPyramid(const uint16_t *frame, int width, int height);

// Shift of one tile in pixels of level 0: two mosaic pixels each, so colours stay in place. The
// fractions, within half a pixel, are left to the merge, which moves the tile by its phase.
struct Shift {
    int16_t x = 0;
    int16_t y = 0;
    float fx = 0;
    float fy = 0;
};

// Level 0 tiles are 16x16 every 8 pixels, the first at -8, as the merge cuts them
constexpr int kStride = 8;
inline int tilesFor(int size) { return (size + kStride - 1) / kStride + 1; }

std::vector<Shift> align(const Pyramid &reference, const Pyramid &alternate);

}  // namespace vcamplus
