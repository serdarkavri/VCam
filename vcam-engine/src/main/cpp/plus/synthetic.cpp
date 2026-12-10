#include "synthetic.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <iomanip>
#include <sstream>

#include "parallel.h"

namespace vcamplus {

namespace {

constexpr float kBlack = 64.0f;
constexpr float kWhite = 1023.0f;

// xorshift64*: repeatable noise
struct Random {
    uint64_t state;
    float next() {
        state ^= state >> 12;
        state ^= state << 25;
        state ^= state >> 27;
        return (static_cast<float>((state * 0x2545F4914F6CDD1DULL) >> 40) + 0.5f) / (1 << 24);
    }
    float gaussian() {
        const float u = next();
        const float v = next();
        return std::sqrt(-2 * std::log(u)) * std::cos(6.2831853f * v);
    }
};

// Gradients, hard edged patches and fine texture, in linear light
float scene(float x, float y, int color, const Scenario &s) {
    const float u = x / s.width;
    const float v = y / s.height;
    float value = 0.15f + 0.35f * (color == 0 ? u : color == 1 ? v : 1 - 0.5f * (u + v));
    if (u > 0.3f && u < 0.7f && v > 0.3f && v < 0.7f) {
        const int check = (static_cast<int>(std::floor(x / 48)) +
                           static_cast<int>(std::floor(y / 48))) & 1;
        value = check ? 0.7f : 0.12f;
    }
    value += 0.07f * std::sin(x * 0.55f) * std::cos(y * 0.4f);
    return std::clamp(value, 0.0f, 1.0f);
}

}  // namespace

Synthetic synthesize(const Scenario &s) {
    Synthetic out;
    const size_t samples = static_cast<size_t>(s.width) * s.height;
    out.frames.assign(s.frames, std::vector<uint16_t>(samples));
    out.truth.resize(samples);
    out.moving.assign(samples, 0);
    // Hand shake in mosaic pixels, fractions included; the first three hold still
    static constexpr float kShake[][2] = {{0, 0},       {0, 0},        {0, 0},      {3.4f, -2.2f},
                                          {-5.6f, 2.6f}, {2.2f, 6.4f}, {-2.8f, -4.2f}, {7.6f, 0.8f}};
    const float radius = s.height * 0.07f;
    for (int f = 0; f < s.frames; f++) {
        const float dx = kShake[f % 8][0];
        const float dy = kShake[f % 8][1];
        const float cx = s.width * (0.12f + (f < 3 ? 0.0f : 0.06f * (f - 2)));
        const float cy = s.height * 0.2f;
        parallelFor(s.height, [&](int y) {
            Random random{0x9E3779B97F4A7C15ULL * static_cast<uint64_t>(f * s.height + y + 1)};
            for (int x = 0; x < s.width; x++) {
                const int color = (y & 1) + (x & 1);  // RGGB
                const size_t i = static_cast<size_t>(y) * s.width + x;
                const bool object = (x - cx) * (x - cx) + (y - cy) * (y - cy) < radius * radius;
                float value = object ? 0.85f : scene(x + dx, y + dy, color, s);
                value *= s.exposure;
                if (f == 0) out.truth[i] = value;
                if (object) out.moving[i] = 1;
                const float sigma = std::sqrt(s.noiseScale * value + s.noiseOffset);
                const float noisy = value + sigma * random.gaussian();
                out.frames[f][i] = static_cast<uint16_t>(
                        std::clamp(kBlack + noisy * (kWhite - kBlack) + 0.5f, 0.0f, kWhite));
            }
        });
    }
    for (auto &frame : out.frames) out.pointers.push_back(frame.data());
    VcamParams &p = out.params;
    p.width = s.width;
    p.height = s.height;
    p.cfa = 0;
    for (float &b : p.black) b = kBlack;
    p.white = kWhite;
    p.noise_scale = s.noiseScale;
    p.noise_offset = s.noiseOffset;
    for (float &n : p.camera_neutral) n = 1;
    p.full_width = s.width;
    p.full_height = s.height;
    return out;
}

double psnr(const float *mosaic, const Synthetic &burst, Region region) {
    const int width = burst.params.width;
    const int height = burst.params.height;
    double sum = 0;
    size_t count = 0;
    for (int y = 32; y < height - 32; y++) {
        for (int x = 32; x < width - 32; x++) {
            const size_t i = static_cast<size_t>(y) * width + x;
            if (region == Region::kStill && burst.moving[i]) continue;
            if (region == Region::kMoving && !burst.moving[i]) continue;
            const double d = mosaic[i] - burst.truth[i];
            sum += d * d;
            count++;
        }
    }
    return 10 * std::log10(1.0 / std::max(sum / std::max<size_t>(count, 1), 1e-12));
}

std::string selfTest() {
    const Scenario scenario;
    const Synthetic burst = synthesize(scenario);
    const VcamParams &p = burst.params;

    std::vector<float> single(burst.truth.size());
    for (size_t i = 0; i < single.size(); i++) {
        single[i] = (burst.frames[0][i] - p.black[0]) / (p.white - p.black[0]);
    }
    Merged merged;
    std::ostringstream out;
    out << std::fixed << std::setprecision(1);
    if (!merge(p, burst.pointers.data(), scenario.frames, merged)) {
        return "VCam Engine+: merge failed";
    }
    const double one = psnr(single.data(), burst, Region::kAll);
    const double all = psnr(merged.mosaic.data(), burst, Region::kAll);
    const double moving = psnr(merged.mosaic.data(), burst, Region::kMoving);
    std::vector<uint8_t> image(burst.truth.size() * 4);
    VcamReport report{};
    const bool finished = finish(p, merged, image.data(), p.width * 4, report);

    out << "VCam Engine+ (" << threadCount() << " threads)\n";
    out << "Noise: one frame " << one << " dB, merged " << all << " dB, moving object " << moving
        << " dB\n";
    out << "Align and merge: " << report.merge_ms << " ms\n";
    out << "Finish: " << report.develop_ms << " ms\n";
    out << "Engine+: " << (finished && all > one + 4 && moving > one ? "OK" : "failed");
    return out.str();
}

}  // namespace vcamplus
