#include "align.h"

#include <algorithm>
#include <cmath>

#include "parallel.h"

namespace vcamplus {

namespace {

Gray reduce(const Gray &src, int factor) {
    Gray out;
    out.width = std::max(src.width / factor, 1);
    out.height = std::max(src.height / factor, 1);
    out.data.resize(static_cast<size_t>(out.width) * out.height);
    parallelFor(out.height, [&](int y) {
        for (int x = 0; x < out.width; x++) {
            float sum = 0;
            for (int j = 0; j < factor; j++) {
                for (int i = 0; i < factor; i++) {
                    sum += src.at(std::min(x * factor + i, src.width - 1),
                                  std::min(y * factor + j, src.height - 1));
                }
            }
            out.data[static_cast<size_t>(y) * out.width + x] = sum / (factor * factor);
        }
    });
    return out;
}

// Sum of absolute differences of a size x size tile against the alternate shifted by (dx, dy)
float distance(const Gray &ref, const Gray &alt, int x0, int y0, int size, int dx, int dy) {
    const bool inside = x0 >= 0 && y0 >= 0 && x0 + size <= ref.width && y0 + size <= ref.height &&
                        x0 + dx >= 0 && y0 + dy >= 0 && x0 + dx + size <= alt.width &&
                        y0 + dy + size <= alt.height;
    float sum = 0;
    if (inside) {
        for (int y = 0; y < size; y++) {
            const float *a = &ref.data[static_cast<size_t>(y0 + y) * ref.width + x0];
            const float *b = &alt.data[static_cast<size_t>(y0 + dy + y) * alt.width + x0 + dx];
            for (int x = 0; x < size; x++) sum += std::fabs(a[x] - b[x]);
        }
        return sum;
    }
    for (int y = 0; y < size; y++) {
        const int ry = std::clamp(y0 + y, 0, ref.height - 1);
        const int ay = std::clamp(y0 + y + dy, 0, alt.height - 1);
        for (int x = 0; x < size; x++) {
            sum += std::fabs(ref.at(std::clamp(x0 + x, 0, ref.width - 1), ry) -
                             alt.at(std::clamp(x0 + x + dx, 0, alt.width - 1), ay));
        }
    }
    return sum;
}

// Sum of squared differences, as distance() but smooth enough to fit a parabola to
float squared(const Gray &ref, const Gray &alt, int x0, int y0, int size, int dx, int dy) {
    float sum = 0;
    for (int y = 0; y < size; y++) {
        const int ry = std::clamp(y0 + y, 0, ref.height - 1);
        const int ay = std::clamp(y0 + y + dy, 0, alt.height - 1);
        for (int x = 0; x < size; x++) {
            const float d = ref.at(std::clamp(x0 + x, 0, ref.width - 1), ry) -
                            alt.at(std::clamp(x0 + x + dx, 0, alt.width - 1), ay);
            sum += d * d;
        }
    }
    return sum;
}

// Where the parabola through three distances one pixel apart is lowest, within half a pixel
float vertex(float before, float at, float after) {
    const float curvature = before + after - 2 * at;
    if (!(curvature > 0)) return 0;
    return std::clamp((before - after) / (2 * curvature), -0.5f, 0.5f);
}

struct Grid {
    std::vector<Shift> shifts;
    int columns = 0;
    int rows = 0;
};

// One level: the best of the coarser level's nearby shifts, then a search around it; on the
// finest level, also the fraction of a pixel
Grid alignLevel(const Gray &ref, const Gray &alt, const Grid *coarser, int size, int radius,
                bool subpixel = false) {
    const int stride = size / 2;
    Grid grid;
    grid.columns = (ref.width + stride - 1) / stride + 1;
    grid.rows = (ref.height + stride - 1) / stride + 1;
    grid.shifts.resize(static_cast<size_t>(grid.columns) * grid.rows);
    parallelFor(grid.rows, [&](int ty) {
        for (int tx = 0; tx < grid.columns; tx++) {
            const int x0 = tx * stride - stride;
            const int y0 = ty * stride - stride;
            int bestX = 0;
            int bestY = 0;
            float best = distance(ref, alt, x0, y0, size, 0, 0);
            if (coarser != nullptr) {
                // Three coarser tiles around this one: at a motion boundary the nearest one
                // may carry the wrong side's shift
                const float cx = (x0 + size / 2) / 4.0f;
                const float cy = (y0 + size / 2) / 4.0f;
                const int coarseStride = size / 2;
                const int ix = std::clamp(static_cast<int>(cx / coarseStride + 0.5f), 0,
                                          coarser->columns - 1);
                const int iy = std::clamp(static_cast<int>(cy / coarseStride + 0.5f), 0,
                                          coarser->rows - 1);
                const int sx = cx > ix * coarseStride ? 1 : -1;
                const int sy = cy > iy * coarseStride ? 1 : -1;
                const int candidates[3][2] = {{ix, iy}, {ix + sx, iy}, {ix, iy + sy}};
                for (const auto &c : candidates) {
                    const int i = std::clamp(c[0], 0, coarser->columns - 1);
                    const int j = std::clamp(c[1], 0, coarser->rows - 1);
                    const Shift s = coarser->shifts[static_cast<size_t>(j) * coarser->columns + i];
                    const float d = distance(ref, alt, x0, y0, size, s.x * 4, s.y * 4);
                    if (d < best) {
                        best = d;
                        bestX = s.x * 4;
                        bestY = s.y * 4;
                    }
                }
            }
            const int centerX = bestX;
            const int centerY = bestY;
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    const float d = distance(ref, alt, x0, y0, size, centerX + dx, centerY + dy);
                    if (d < best) {
                        best = d;
                        bestX = centerX + dx;
                        bestY = centerY + dy;
                    }
                }
            }
            Shift &shift = grid.shifts[static_cast<size_t>(ty) * grid.columns + tx];
            shift.x = static_cast<int16_t>(bestX);
            shift.y = static_cast<int16_t>(bestY);
            if (subpixel) {
                const float at = squared(ref, alt, x0, y0, size, bestX, bestY);
                shift.fx = vertex(squared(ref, alt, x0, y0, size, bestX - 1, bestY), at,
                                  squared(ref, alt, x0, y0, size, bestX + 1, bestY));
                shift.fy = vertex(squared(ref, alt, x0, y0, size, bestX, bestY - 1), at,
                                  squared(ref, alt, x0, y0, size, bestX, bestY + 1));
            }
        }
    });
    return grid;
}

}  // namespace

Pyramid buildPyramid(const uint16_t *frame, int width, int height) {
    Pyramid p;
    Gray &base = p.level[0];
    base.width = width / 2;
    base.height = height / 2;
    base.data.resize(static_cast<size_t>(base.width) * base.height);
    parallelFor(base.height, [&](int y) {
        const uint16_t *top = frame + static_cast<size_t>(2 * y) * width;
        const uint16_t *bottom = top + width;
        float *out = &base.data[static_cast<size_t>(y) * base.width];
        for (int x = 0; x < base.width; x++) {
            out[x] = 0.25f * (top[2 * x] + top[2 * x + 1] + bottom[2 * x] + bottom[2 * x + 1]);
        }
    });
    p.level[1] = reduce(base, 4);
    p.level[2] = reduce(p.level[1], 4);
    return p;
}

std::vector<Shift> align(const Pyramid &reference, const Pyramid &alternate) {
    const Grid coarse = alignLevel(reference.level[2], alternate.level[2], nullptr, 16, 4);
    const Grid middle = alignLevel(reference.level[1], alternate.level[1], &coarse, 16, 2);
    Grid fine = alignLevel(reference.level[0], alternate.level[0], &middle, 16, 2, true);
    return std::move(fine.shifts);
}

}  // namespace vcamplus
