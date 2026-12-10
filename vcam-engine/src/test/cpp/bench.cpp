// Host test and benchmark of VCam Engine+, also against the Rust core on the same bursts. Not
// part of the app. From vcam-engine/, after `cargo build --release` in rust/:
//
//   clang++ -std=c++20 -O3 -ffast-math -fno-finite-math-only -pthread src/test/cpp/bench.cpp
//       src/main/cpp/plus/*.cpp <cargo target>/release/libvcam_core.a -ldl -o bench
//
// `bench` checks quality and exits non-zero on a regression; `bench full` also times 12 MP.
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

#include "../../main/cpp/plus/parallel.h"
#include "../../main/cpp/plus/synthetic.h"

using namespace vcamplus;

namespace {

struct Scores {
    double all, moving, ms;
};

Scores plus(const Synthetic &burst, int count) {
    Merged merged;
    if (!merge(burst.params, burst.pointers.data(), count, merged)) return {0, 0, 0};
    return {psnr(merged.mosaic.data(), burst, Region::kAll),
            psnr(merged.mosaic.data(), burst, Region::kMoving), merged.mergeMs};
}

Scores rust(const Synthetic &burst, int count) {
    VcamMerged *merged = nullptr;
    if (vcam_merge(&burst.params, burst.pointers.data(), count, &merged) != 0) return {0, 0, 0};
    std::vector<float> mosaic(burst.truth.size());
    vcam_merged_samples(merged, mosaic.data(), mosaic.size());
    std::vector<uint8_t> image(burst.truth.size() * 4);
    VcamReport report{};
    vcam_develop(&burst.params, merged, image.data(), burst.params.width * 4, &report);
    return {psnr(mosaic.data(), burst, Region::kAll), psnr(mosaic.data(), burst, Region::kMoving),
            report.merge_ms};
}

// Mean luma, red and blue of RGBA or ARGB pixels, in display levels
struct Means {
    double luma = 0, red = 0, blue = 0;
    void add(double r, double g, double b) {
        luma += 0.299 * r + 0.587 * g + 0.114 * b;
        red += r;
        blue += b;
    }
    void divide(size_t count) {
        luma /= count;
        red /= count;
        blue /= count;
    }
};

std::vector<uint8_t> develop(const Synthetic &burst, const Look &look) {
    Merged merged;
    merge(burst.params, burst.pointers.data(), static_cast<int>(burst.pointers.size()), merged);
    std::vector<uint8_t> image(burst.truth.size() * 4);
    VcamReport report{};
    finish(burst.params, merged, image.data(), burst.params.width * 4, report, look);
    return image;
}

// A viewfinder darker and warmer than the engine's own rendering: the photo has to follow it
bool followsLook() {
    const Synthetic burst = synthesize(Scenario{});
    const std::vector<uint8_t> own = develop(burst, {});
    std::vector<int32_t> finder;
    Means wanted;
    for (size_t i = 0; i < burst.truth.size(); i += 7) {
        const double r = std::pow(own[4 * i] / 255.0, 1.4) * 255 * 1.08;
        const double g = std::pow(own[4 * i + 1] / 255.0, 1.4) * 255;
        const double b = std::pow(own[4 * i + 2] / 255.0, 1.4) * 255 * 0.9;
        const uint32_t red = static_cast<uint32_t>(std::min(r, 255.0));
        const uint32_t green = static_cast<uint32_t>(std::min(g, 255.0));
        const uint32_t blue = static_cast<uint32_t>(std::min(b, 255.0));
        finder.push_back(static_cast<int32_t>(0xFF000000u | red << 16 | green << 8 | blue));
        wanted.add(red, green, blue);
    }
    wanted.divide(finder.size());
    const std::vector<uint8_t> matched =
            develop(burst, {finder.data(), static_cast<int>(finder.size())});
    Means before, after;
    for (size_t i = 0; i < burst.truth.size(); i++) {
        before.add(own[4 * i], own[4 * i + 1], own[4 * i + 2]);
        after.add(matched[4 * i], matched[4 * i + 1], matched[4 * i + 2]);
    }
    before.divide(burst.truth.size());
    after.divide(burst.truth.size());
    std::printf("viewfinder luma/R/B %.0f/%.0f/%.0f | own %.0f/%.0f/%.0f | matched %.0f/%.0f/%.0f\n",
                wanted.luma, wanted.red, wanted.blue, before.luma, before.red, before.blue,
                after.luma, after.red, after.blue);
    return std::abs(after.luma - wanted.luma) < 6 && std::abs(after.red - wanted.red) < 10 &&
           std::abs(after.blue - wanted.blue) < 10;
}

}  // namespace

int main(int argc, char **argv) {
    struct Case {
        const char *name;
        float exposure, scale, offset;
    };
    const Case cases[] = {{"bright", 0.8f, 0.0006f, 0.000004f},
                          {"indoor", 0.8f, 0.004f, 0.00002f},
                          {"dark  ", 0.25f, 0.008f, 0.0001f}};
    bool good = true;
    for (const Case &c : cases) {
        Scenario s;
        s.exposure = c.exposure;
        s.noiseScale = c.scale;
        s.noiseOffset = c.offset;
        const Synthetic burst = synthesize(s);
        std::vector<float> single(burst.truth.size());
        for (size_t i = 0; i < single.size(); i++) {
            single[i] = (burst.frames[0][i] - burst.params.black[0]) /
                        (burst.params.white - burst.params.black[0]);
        }
        const double one = psnr(single.data(), burst, Region::kAll);
        const Scores a = plus(burst, s.frames);
        const Scores b = rust(burst, s.frames);
        std::printf("%s one frame %.1f dB | Engine+ %.1f dB (moving %.1f), %.0f ms | "
                    "Rust %.1f dB (moving %.1f), %.0f ms\n",
                    c.name, one, a.all, a.moving, a.ms, b.all, b.moving, b.ms);
        good = good && a.all > one + 4 && a.moving > one;
    }
    good = followsLook() && good;
    std::puts(selfTest().c_str());
    if (argc > 1 && std::strcmp(argv[1], "full") == 0) {
        Scenario s;
        s.width = 4000;
        s.height = 3000;
        s.frames = 15;
        const Synthetic burst = synthesize(s);
        Merged merged;
        merge(burst.params, burst.pointers.data(), s.frames, merged);
        std::vector<uint8_t> image(burst.truth.size() * 4);
        VcamReport report{};
        finish(burst.params, merged, image.data(), s.width * 4, report);
        std::printf("12 MP, 15 frames: merge %.0f ms, finish %.0f ms\n", report.merge_ms,
                    report.develop_ms);
        const Scores b = rust(burst, s.frames);
        std::printf("12 MP, 15 frames: Rust merge %.0f ms\n", b.ms);
    }
    std::puts(good ? "OK" : "FAILED");
    return good ? 0 : 1;
}
