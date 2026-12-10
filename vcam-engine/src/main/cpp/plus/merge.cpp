// Temporal Wiener merge of aligned 16x16 tiles in the frequency domain, then a Wiener denoise of
// the merged spectrum, overlap-added with a raised cosine window (HDR+ paper, section 5).
#include <algorithm>
#include <chrono>
#include <cmath>

#include "align.h"
#include "engine.h"
#include "fft16.h"
#include "parallel.h"

namespace vcamplus {

namespace {

constexpr int kArea = kTile * kTile;
// Frames considered for the reference
constexpr int kCandidates = 3;
// How much larger than pure noise a difference may be before a frame stops counting
constexpr float kTemporal = 8.0f;

struct Alternate {
    const uint16_t *frame;
    std::vector<Shift> shifts;
};

struct Sensor {
    int width;
    int height;
    f4 black;
    f4 scale;
};

inline int mirrored(int v, int size) {
    if (v < 0) v = -v;
    if (v >= size) v = 2 * size - 2 - v;
    return std::clamp(v, 0, size - 1);
}

// The four Bayer samples of each quad of a tile, normalised, into the real or imaginary part
void load(const Sensor &s, const uint16_t *frame, int ox, int oy, c4 *tile, bool imaginary) {
    const int cw = s.width / 2;
    const int ch = s.height / 2;
    for (int j = 0; j < kTile; j++) {
        const uint16_t *top = frame + static_cast<size_t>(2 * mirrored(oy + j, ch)) * s.width;
        const uint16_t *bottom = top + s.width;
        for (int i = 0; i < kTile; i++) {
            const int x = 2 * mirrored(ox + i, cw);
            const f4 v = {static_cast<float>(top[x]), static_cast<float>(top[x + 1]),
                          static_cast<float>(bottom[x]), static_cast<float>(bottom[x + 1])};
            const f4 n = (v - s.black) * s.scale;
            if (imaginary) {
                tile[j * kTile + i].im = n;
            } else {
                tile[j * kTile + i].re = n;
            }
        }
    }
}

// The phase that moves a tile by a fraction of a pixel: e^(2 pi i k d / 16) along each axis, for
// fractions in steps of a sixteenth
constexpr int kPhases = 17;

struct Phase {
    float re[kTile];
    float im[kTile];
};

struct Phases {
    Phase at[kPhases];
    Phases() {
        for (int n = 0; n < kPhases; n++) {
            const float d = static_cast<float>(n - kPhases / 2) / (kPhases - 1);
            for (int k = 0; k < kTile; k++) {
                const int f = k < kTile / 2 ? k : k - kTile;
                const float angle = 6.2831853f * static_cast<float>(f) * d / kTile;
                at[n].re[k] = std::cos(angle);
                // The highest frequency stands for both signs: it can only fade
                at[n].im[k] = k == kTile / 2 ? 0.0f : std::sin(angle);
            }
        }
    }
};

struct Ramp {
    const Phase *x = nullptr;
    const Phase *y = nullptr;
};

Ramp rampOf(const Shift &s) {
    static const Phases phases;
    auto step = [](float d) {
        return std::clamp(static_cast<int>(std::lround(d * (kPhases - 1))) + kPhases / 2, 0, kPhases - 1);
    };
    const int x = step(s.fx);
    const int y = step(s.fy);
    if (x == kPhases / 2 && y == kPhases / 2) return {};
    return {&phases.at[x], &phases.at[y]};
}

inline c4 moved(const c4 &v, const Ramp &r, int kx, int ky) {
    if (r.x == nullptr) return v;
    const float cr = r.x->re[kx] * r.y->re[ky] - r.x->im[kx] * r.y->im[ky];
    const float ci = r.x->re[kx] * r.y->im[ky] + r.x->im[kx] * r.y->re[ky];
    return {v.re * cr - v.im * ci, v.re * ci + v.im * cr};
}

struct Sums {
    c4 spectrum[kArea];
    f4 rejected[kArea];  // sum of A
    f4 kept[kArea];      // sum of (1 - A) squared
};

inline void accumulate(const c4 &ref, const c4 &alt, f4 noise, Sums &sums, int k) {
    const f4 dre = ref.re - alt.re;
    const f4 dim = ref.im - alt.im;
    const f4 d2 = dre * dre + dim * dim;
    const f4 a = d2 / (d2 + noise);
    sums.spectrum[k].re += alt.re + a * dre;
    sums.spectrum[k].im += alt.im + a * dim;
    sums.rejected[k] += a;
    sums.kept[k] += (1.0f - a) * (1.0f - a);
}

struct Plan {
    Sensor sensor;
    const uint16_t *reference;
    std::vector<Alternate> alternates;
    float noiseScale;
    float noiseOffset;
    int tilesX;
    float window[kTile];
    // Spatial denoise strength by frequency; zero at the constant term
    float shape[kArea];
};

void mergeTile(const Plan &plan, int tx, int ty, float *mosaic) {
    const Sensor &s = plan.sensor;
    const int ox = tx * kStride - kStride;
    const int oy = ty * kStride - kStride;

    c4 ref[kArea] = {};
    load(s, plan.reference, ox, oy, ref, false);
    f4 mean = {0, 0, 0, 0};
    for (const c4 &v : ref) mean += v.re;
    mean /= static_cast<float>(kArea);
    f4 variance;
    for (int c = 0; c < 4; c++) {
        variance[c] = plan.noiseScale * std::max(mean[c], 0.0f) + plan.noiseOffset;
    }
    forward(ref);
    // Variance of a coefficient of one tile, and of the difference of two
    const f4 single = variance * static_cast<float>(kArea);
    const f4 noise = single * (2.0f * kTemporal);

    Sums sums;
    for (int k = 0; k < kArea; k++) {
        sums.spectrum[k] = ref[k];
        sums.rejected[k] = f4{0, 0, 0, 0};
        sums.kept[k] = f4{0, 0, 0, 0};
    }

    const size_t index = static_cast<size_t>(ty) * plan.tilesX + tx;
    const size_t count = plan.alternates.size();
    // Two real tiles share one transform: one in the real part, one in the imaginary
    for (size_t n = 0; n < count; n += 2) {
        const bool pair = n + 1 < count;
        c4 packed[kArea] = {};
        const Shift a = plan.alternates[n].shifts[index];
        const Ramp rampA = rampOf(a);
        load(s, plan.alternates[n].frame, ox + a.x, oy + a.y, packed, false);
        Ramp rampB;
        if (pair) {
            const Shift b = plan.alternates[n + 1].shifts[index];
            rampB = rampOf(b);
            load(s, plan.alternates[n + 1].frame, ox + b.x, oy + b.y, packed, true);
        }
        forward(packed);
        for (int ky = 0; ky < kTile; ky++) {
            for (int kx = 0; kx < kTile; kx++) {
                const int k = ky * kTile + kx;
                const int m = ((kTile - ky) % kTile) * kTile + (kTile - kx) % kTile;
                const c4 first = moved({(packed[k].re + packed[m].re) * 0.5f,
                                        (packed[k].im - packed[m].im) * 0.5f},
                                       rampA, kx, ky);
                accumulate(ref[k], first, noise, sums, k);
                if (pair) {
                    const c4 second = moved({(packed[k].im + packed[m].im) * 0.5f,
                                             (packed[m].re - packed[k].re) * 0.5f},
                                            rampB, kx, ky);
                    accumulate(ref[k], second, noise, sums, k);
                }
            }
        }
    }

    const float inverseFrames = 1.0f / static_cast<float>(count + 1);
    for (int k = 0; k < kArea; k++) {
        c4 &m = sums.spectrum[k];
        m.re *= inverseFrames;
        m.im *= inverseFrames;
        // Noise left after the merge: where frames were rejected there is more of it
        const f4 own = 1.0f + sums.rejected[k];
        const f4 left = single * (own * own + sums.kept[k]) * (inverseFrames * inverseFrames);
        const f4 power = m.re * m.re + m.im * m.im;
        const f4 gain = power / (power + left * plan.shape[k] + 1e-20f);
        if (plan.shape[k] > 0) {
            m.re *= gain;
            m.im *= gain;
        }
    }
    inverse(sums.spectrum);

    const int cw = s.width / 2;
    const int ch = s.height / 2;
    for (int j = 0; j < kTile; j++) {
        const int y = oy + j;
        if (y < 0 || y >= ch) continue;
        float *top = mosaic + static_cast<size_t>(2 * y) * s.width;
        float *bottom = top + s.width;
        for (int i = 0; i < kTile; i++) {
            const int x = ox + i;
            if (x < 0 || x >= cw) continue;
            const f4 v = sums.spectrum[j * kTile + i].re * (plan.window[i] * plan.window[j]);
            top[2 * x] += v[0];
            top[2 * x + 1] += v[1];
            bottom[2 * x] += v[2];
            bottom[2 * x + 1] += v[3];
        }
    }
}

// Gradient energy: the sharpest of the first frames moved least while it was exposed
double sharpness(const Gray &g) {
    double sum = 0;
    for (int y = 0; y + 1 < g.height; y += 2) {
        for (int x = 0; x + 1 < g.width; x += 2) {
            const float v = g.at(x, y);
            sum += std::fabs(g.at(x + 1, y) - v) + std::fabs(g.at(x, y + 1) - v);
        }
    }
    return sum;
}

}  // namespace

bool merge(const VcamParams &p, const uint16_t *const *frames, int count, Merged &out) {
    const int width = static_cast<int>(p.width);
    const int height = static_cast<int>(p.height);
    if (frames == nullptr || count < 1 || width < 32 || height < 32 || width % 2 != 0 ||
        height % 2 != 0) {
        return false;
    }
    const auto started = std::chrono::steady_clock::now();

    int reference = 0;
    Pyramid referencePyramid = buildPyramid(frames[0], width, height);
    double best = sharpness(referencePyramid.level[0]);
    for (int i = 1; i < std::min(count, kCandidates); i++) {
        Pyramid candidate = buildPyramid(frames[i], width, height);
        const double score = sharpness(candidate.level[0]);
        if (score > best) {
            best = score;
            reference = i;
            referencePyramid = std::move(candidate);
        }
    }

    Plan plan{};
    plan.sensor.width = width;
    plan.sensor.height = height;
    for (int c = 0; c < 4; c++) {
        plan.sensor.black[c] = p.black[c];
        plan.sensor.scale[c] = 1.0f / std::max(p.white - p.black[c], 1.0f);
    }
    plan.reference = frames[reference];
    plan.noiseScale = std::max(p.noise_scale, 1e-7f);
    plan.noiseOffset = std::max(p.noise_offset, 1e-9f);
    plan.tilesX = tilesFor(width / 2);
    for (int i = 0; i < kTile; i++) {
        plan.window[i] = 0.5f - 0.5f * std::cos(6.2831853f * (i + 0.5f) / kTile);
    }
    // Night shots trade a little texture for less noise; by day the merge alone has removed
    // enough of it that skin and cloth can keep their grain
    const float strength = p.style == 1 ? 1.4f : 0.65f;
    for (int ky = 0; ky < kTile; ky++) {
        for (int kx = 0; kx < kTile; kx++) {
            const float fx = static_cast<float>(std::min(kx, kTile - kx));
            const float fy = static_cast<float>(std::min(ky, kTile - ky));
            plan.shape[ky * kTile + kx] =
                    strength * std::min(std::sqrt(fx * fx + fy * fy) / 4.0f, 2.0f);
        }
    }
    for (int i = 0; i < count; i++) {
        if (i == reference) continue;
        plan.alternates.push_back(
                {frames[i], align(referencePyramid, buildPyramid(frames[i], width, height))});
    }

    out.width = width;
    out.height = height;
    out.frames = count;
    out.reference = reference;
    out.mosaic.assign(static_cast<size_t>(width) * height, 0.0f);
    const int tilesY = tilesFor(height / 2);
    // Rows of tiles two apart do not overlap, so they can be added at the same time
    for (int parity = 0; parity < 2; parity++) {
        parallelFor((tilesY - parity + 1) / 2, [&](int r) {
            for (int tx = 0; tx < plan.tilesX; tx++) {
                mergeTile(plan, tx, 2 * r + parity, out.mosaic.data());
            }
        });
    }
    out.mergeMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - started).count();
    return true;
}

}  // namespace vcamplus
