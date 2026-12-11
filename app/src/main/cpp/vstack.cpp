#include "vstack.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>

namespace vstack {

namespace {

// Weight of a frame's sample that merges fully; the reference always has it
constexpr int kFullWeight = 16;

// Patches of the full size alignment step: one in the centre and four around it
constexpr int kCentrePatch = 512;
constexpr int kSidePatch = 256;

// A noisy frame's samples merge fully up to kNoiseFull and not at all from kNoiseZero standard
// deviations of its difference to the reference (two frames' noise), and never from
// kMaxZeroWeightDiff on, which keeps moving things out even in the darkest frames
constexpr float kNoiseFull = 1.f;
constexpr float kNoiseZero = 3.f;
constexpr int kMaxZeroWeightDiff = 64;

// The unsharp mask turns noise of standard deviation s into detail of about 0.8 s; differences
// up to kCoring s, 1.5 times that, are left alone
constexpr float kCoring = 1.2f;

struct Shift {
    int dx;
    int dy;
};

// Part of the reference compared, in its own coordinates, end exclusive
struct Rect {
    int x0, y0, x1, y1;
};

// Averages 2x2 blocks. dst is (w / 2) x (h / 2), packed.
void halve(const uint8_t* src, int stride, int w, int h, uint8_t* dst) {
    const int dw = w / 2, dh = h / 2;
    for (int y = 0; y < dh; ++y) {
        const uint8_t* r0 = src + static_cast<ptrdiff_t>(2 * y) * stride;
        const uint8_t* r1 = r0 + stride;
        uint8_t* out = dst + static_cast<ptrdiff_t>(y) * dw;
        for (int x = 0; x < dw; ++x) {
            const unsigned s = r0[2 * x] + r0[2 * x + 1] + r1[2 * x] + r1[2 * x + 1];
            out[x] = static_cast<uint8_t>((s + 2) >> 2);
        }
    }
}

// Averages factor x factor blocks. dst is (w / factor) x (h / factor), packed.
void boxDown(const uint8_t* src, int stride, int w, int h, int factor, uint8_t* dst) {
    const int dw = w / factor, dh = h / factor;
    const int area = factor * factor;
    std::vector<uint32_t> sums(dw);
    for (int y = 0; y < dh; ++y) {
        std::fill(sums.begin(), sums.end(), 0u);
        for (int r = 0; r < factor; ++r) {
            const uint8_t* row = src + static_cast<ptrdiff_t>(y * factor + r) * stride;
            for (int x = 0; x < dw; ++x) {
                uint32_t s = 0;
                for (int c = 0; c < factor; ++c) s += row[x * factor + c];
                sums[x] += s;
            }
        }
        uint8_t* out = dst + static_cast<ptrdiff_t>(y) * dw;
        for (int x = 0; x < dw; ++x) out[x] = static_cast<uint8_t>((sums[x] + area / 2) / area);
    }
}

// The part of a w x h image that every move of up to |center| + radius keeps inside
bool safeArea(int w, int h, Shift center, int radius, Rect& out) {
    const int mx = std::abs(center.dx) + radius;
    const int my = std::abs(center.dy) + radius;
    if (2 * mx >= w || 2 * my >= h) return false;
    out = {mx, my, w - mx, h - my};
    return true;
}

// Best translation of img against ref within radius of center, by the sum of absolute
// differences over rects, which must lie in the safe area. Every candidate is compared over the
// same reference area, so sums compare directly. rowStep thins the rows for speed.
Shift search(const uint8_t* ref, int refStride, const uint8_t* img, int imgStride,
             const Rect* rects, int rectCount, Shift center, int radius, int rowStep) {
    Shift best = center;
    uint64_t bestSum = UINT64_MAX;
    for (int dy = center.dy - radius; dy <= center.dy + radius; ++dy) {
        for (int dx = center.dx - radius; dx <= center.dx + radius; ++dx) {
            uint64_t sum = 0;
            for (int r = 0; r < rectCount; ++r) {
                const Rect& area = rects[r];
                const int n = area.x1 - area.x0;
                for (int y = area.y0; y < area.y1; y += rowStep) {
                    const uint8_t* a = ref + static_cast<ptrdiff_t>(y) * refStride + area.x0;
                    const uint8_t* b =
                        img + static_cast<ptrdiff_t>(y + dy) * imgStride + area.x0 + dx;
                    uint32_t rowSum = 0;
                    for (int i = 0; i < n; ++i) {
                        rowSum += static_cast<uint32_t>(std::abs(int(a[i]) - int(b[i])));
                    }
                    sum += rowSum;
                }
            }
            // Ties keep the move closest to the coarser step's estimate
            const bool closer = sum == bestSum &&
                std::abs(dx - center.dx) + std::abs(dy - center.dy) <
                    std::abs(best.dx - center.dx) + std::abs(best.dy - center.dy);
            if (sum < bestSum || closer) {
                bestSum = sum;
                best = {dx, dy};
            }
        }
    }
    return best;
}

Shift searchWhole(const uint8_t* ref, int refStride, const uint8_t* img, int imgStride, int w,
                  int h, Shift center, int radius, int rowStep) {
    Rect area{};
    if (!safeArea(w, h, center, radius, area)) return center;
    return search(ref, refStride, img, imgStride, &area, 1, center, radius, rowStep);
}

// The full size step compares a centre patch, where the subject usually is, and four smaller
// ones around it, every row. When the phone turned a little between frames no single shift
// fits everywhere, and this one favours the subject.
Shift searchPatches(const uint8_t* ref, int refStride, const uint8_t* img, int imgStride, int w,
                    int h, Shift center, int radius) {
    Rect area{};
    if (!safeArea(w, h, center, radius, area)) return center;
    struct Patch {
        int cx, cy, size;
    };
    const Patch patches[] = {
        {w / 2, h / 2, kCentrePatch},
        {w / 4, h / 4, kSidePatch},
        {3 * w / 4, h / 4, kSidePatch},
        {w / 4, 3 * h / 4, kSidePatch},
        {3 * w / 4, 3 * h / 4, kSidePatch},
    };
    Rect rects[5];
    int count = 0;
    for (const Patch& p : patches) {
        const Rect r{std::max(area.x0, p.cx - p.size / 2), std::max(area.y0, p.cy - p.size / 2),
                     std::min(area.x1, p.cx + p.size / 2), std::min(area.y1, p.cy + p.size / 2)};
        if (r.x1 > r.x0 && r.y1 > r.y0) rects[count++] = r;
    }
    if (count == 0) return center;
    return search(ref, refStride, img, imgStride, rects, count, center, radius, 1);
}

// Standard deviation of the luma difference between the aligned frame and the reference, which
// is sqrt(2) times a frame's noise. Read off the 25th percentile of the absolute differences
// (0.3186 standard deviations for normal noise), low enough to leave out edges, fine texture a
// little out of place and motion. Every 4th row and column of the overlap [x0, x1) x [y0, y1)
// in reference coordinates; clipped samples are left out.
float diffSigma(const uint8_t* ref, int refStride, const uint8_t* img, int imgStride, int x0,
                int x1, int y0, int y1, int dx, int dy) {
    uint32_t hist[256] = {};
    uint32_t n = 0;
    for (int row = y0; row < y1; row += 4) {
        const uint8_t* a = ref + static_cast<ptrdiff_t>(row) * refStride;
        const uint8_t* b = img + static_cast<ptrdiff_t>(row + dy) * imgStride + dx;
        for (int x = x0; x < x1; x += 4) {
            const int r = a[x];
            if (r < 4 || r > 251) continue;
            ++hist[std::abs(int(b[x]) - r)];
            ++n;
        }
    }
    if (n == 0) return 0.f;
    const float target = 0.25f * static_cast<float>(n);
    float below = 0.f;
    for (int k = 0; k < 256; ++k) {
        if (below + static_cast<float>(hist[k]) >= target) {
            // Bin k holds differences from k - 0.5 to k + 0.5, bin 0 from 0 to 0.5
            const float lo = k == 0 ? 0.f : static_cast<float>(k) - 0.5f;
            const float width = k == 0 ? 0.5f : 1.f;
            return (lo + width * (target - below) / static_cast<float>(hist[k])) / 0.3186f;
        }
        below += static_cast<float>(hist[k]);
    }
    return 255.f / 0.3186f;
}

// Copies src (sw x sh, packed) into dst turned clockwise by rotation, then mirrored left to
// right. dst is addressed with its own pixel and row strides, so this also interleaves NV21's
// V and U.
void transformPlane(const uint8_t* src, int sw, int sh, int rotation, bool mirror,
                    uint8_t* dst, int dstPixelStride, int dstRowStride) {
    const bool swap = rotation == 90 || rotation == 270;
    const int ow = swap ? sh : sw;
    const int oh = swap ? sw : sh;
    // Output column ox reads the unmirrored output column c0 + s * ox
    const ptrdiff_t c0 = mirror ? ow - 1 : 0;
    const ptrdiff_t s = mirror ? -1 : 1;
    // Source index = a + ox * bx + oy * by
    ptrdiff_t a, bx, by;
    switch (rotation) {
        case 90:
            a = (sh - 1 - c0) * sw;
            bx = -s * sw;
            by = 1;
            break;
        case 180:
            a = static_cast<ptrdiff_t>(sh - 1) * sw + (sw - 1 - c0);
            bx = -s;
            by = -sw;
            break;
        case 270:
            a = c0 * sw + (sw - 1);
            bx = s * sw;
            by = -1;
            break;
        default:
            a = c0;
            bx = s;
            by = sw;
            break;
    }
    // Tiles keep the strided reads of a quarter turn in cache
    constexpr int kTile = 64;
    for (int ty = 0; ty < oh; ty += kTile) {
        const int yEnd = std::min(ty + kTile, oh);
        for (int tx = 0; tx < ow; tx += kTile) {
            const int xEnd = std::min(tx + kTile, ow);
            for (int oy = ty; oy < yEnd; ++oy) {
                const ptrdiff_t row = a + oy * by;
                uint8_t* d = dst + static_cast<ptrdiff_t>(oy) * dstRowStride +
                             static_cast<ptrdiff_t>(tx) * dstPixelStride;
                for (int ox = tx; ox < xEnd; ++ox, d += dstPixelStride) *d = src[row + ox * bx];
            }
        }
    }
}

// Adds one chroma row of the frame with the mean weight of its 2x2 luma block. u0/v0 point at
// the frame's sample that lands on the row's first chroma sample, u1/v1 at the same in the next
// row; with an odd luma shift the chroma falls half a sample between them, and the samples
// are averaged there (ox is the column step, 0 or 1; u1 == u0 for an even row shift). PS is the
// pixel stride when it is known at compile time (1 planar, 2 semi-planar), 0 to read it at run
// time; a known stride lets the compiler vectorise the strided loads.
template <int PS>
void mergeChromaRow(const uint8_t* u0, const uint8_t* u1, const uint8_t* v0, const uint8_t* v1,
                    int ups, int vps, int ox, const uint8_t* w0, const uint8_t* w1, int from,
                    int to, uint16_t* accU, uint16_t* accV, uint8_t* weight) {
    const ptrdiff_t up = PS ? PS : ups;
    const ptrdiff_t vp = PS ? PS : vps;
    const ptrdiff_t uo = ox * up, vo = ox * vp;
    for (int x = from; x < to; ++x) {
        const int w = (w0[2 * x] + w0[2 * x + 1] + w1[2 * x] + w1[2 * x + 1] + 2) >> 2;
        const ptrdiff_t su = x * up, sv = x * vp;
        const int uv = (u0[su] + u0[su + uo] + u1[su] + u1[su + uo] + 2) >> 2;
        const int vv = (v0[sv] + v0[sv + vo] + v1[sv] + v1[sv + vo] + 2) >> 2;
        accU[x] = static_cast<uint16_t>(accU[x] + w * uv);
        accV[x] = static_cast<uint16_t>(accV[x] + w * vv);
        weight[x] = static_cast<uint8_t>(weight[x] + w);
    }
}

// acc / weight rounded, through a reciprocal table. weight is never 0: the reference is in.
void normalize(const uint16_t* acc, const uint8_t* weight, size_t n, uint8_t* out) {
    uint32_t recip[256];
    recip[0] = 0;
    for (uint32_t w = 1; w < 256; ++w) recip[w] = ((1u << 24) + w / 2) / w;
    for (size_t i = 0; i < n; ++i) {
        const uint64_t v = (uint64_t(acc[i]) * recip[weight[i]] + (1u << 23)) >> 24;
        out[i] = static_cast<uint8_t>(v > 255 ? 255 : v);
    }
}

}  // namespace

Stacker::Stacker(int width, int height, const Params& params)
    : w_(width & ~1), h_(height & ~1), cw_(w_ / 2), ch_(h_ / 2),
      hw_(w_ / 2), hh_(h_ / 2), ew_(hw_ / 4), eh_(hh_ / 4) {
    params_.fullWeightDiff = std::clamp(params.fullWeightDiff, 0, kMaxZeroWeightDiff - 1);
    params_.zeroWeightDiff =
        std::clamp(params.zeroWeightDiff, params_.fullWeightDiff + 1, kMaxZeroWeightDiff);
    params_.sharpenAmount = std::max(0.f, params.sharpenAmount);
    params_.sharpenThreshold = std::clamp(params.sharpenThreshold, 0, 255);
    params_.sharpenLimit = std::clamp(params.sharpenLimit, 0, 127);

    const size_t n = static_cast<size_t>(w_) * h_;
    const size_t cn = static_cast<size_t>(cw_) * ch_;
    refY_.resize(n);
    refHalf_.resize(static_cast<size_t>(hw_) * hh_);
    refEighth_.resize(static_cast<size_t>(ew_) * eh_);
    half_.resize(refHalf_.size());
    eighth_.resize(refEighth_.size());
    weight_.resize(n);
    accY_.resize(n);
    weightY_.resize(n);
    accU_.resize(cn);
    accV_.resize(cn);
    weightUV_.resize(cn);
}

void Stacker::setWeights(int full, int zero) {
    for (int d = 0; d < 256; ++d) {
        int w;
        if (d <= full) {
            w = kFullWeight;
        } else if (d >= zero) {
            w = 0;
        } else {
            w = ((zero - d) * kFullWeight) / (zero - full);
        }
        weightOf_[d] = static_cast<uint8_t>(w);
    }
}

void Stacker::outputSize(int width, int height, int rotation, int& outWidth, int& outHeight) {
    const int w = width & ~1, h = height & ~1;
    const bool swap = rotation == 90 || rotation == 270;
    outWidth = swap ? h : w;
    outHeight = swap ? w : h;
}

void Stacker::start(const Plane& y, const Plane& u, const Plane& v) {
    for (int row = 0; row < h_; ++row) {
        const uint8_t* src = y.data + static_cast<ptrdiff_t>(row) * y.rowStride;
        const size_t o = static_cast<size_t>(row) * w_;
        std::memcpy(&refY_[o], src, w_);
        for (int x = 0; x < w_; ++x) accY_[o + x] = static_cast<uint16_t>(kFullWeight * src[x]);
    }
    std::fill(weightY_.begin(), weightY_.end(), kFullWeight);
    for (int row = 0; row < ch_; ++row) {
        const uint8_t* su = u.data + static_cast<ptrdiff_t>(row) * u.rowStride;
        const uint8_t* sv = v.data + static_cast<ptrdiff_t>(row) * v.rowStride;
        const size_t o = static_cast<size_t>(row) * cw_;
        for (int x = 0; x < cw_; ++x) {
            accU_[o + x] = static_cast<uint16_t>(
                kFullWeight * su[static_cast<ptrdiff_t>(x) * u.pixelStride]);
            accV_[o + x] = static_cast<uint16_t>(
                kFullWeight * sv[static_cast<ptrdiff_t>(x) * v.pixelStride]);
        }
    }
    std::fill(weightUV_.begin(), weightUV_.end(), kFullWeight);
    noiseSum_ = 0.f;
    noiseFrames_ = 0;
    halve(refY_.data(), w_, w_, h_, refHalf_.data());
    boxDown(refHalf_.data(), hw_, hw_, hh_, 4, refEighth_.data());
}

bool Stacker::add(const Plane& y, const Plane& u, const Plane& v, FrameReport& report) {
    if (y.pixelStride != 1 || u.pixelStride < 1 || v.pixelStride < 1) return false;
    if (frames_ >= kMaxFrames) return false;

    if (frames_ == 0) {
        start(y, u, v);
        frames_ = 1;
        report = {0, 0, 1.f, 0.f};
        return true;
    }

    // Coarse to fine: +-4 at 1/8 covers +-32 pixels, +-3 at 1/2 narrows it to a pixel or two,
    // and +-2 at full size on the patches settles the exact pixel
    halve(y.data, y.rowStride, w_, h_, half_.data());
    boxDown(half_.data(), hw_, hw_, hh_, 4, eighth_.data());
    Shift s = searchWhole(refEighth_.data(), ew_, eighth_.data(), ew_, ew_, eh_, {0, 0}, 4, 1);
    s = searchWhole(refHalf_.data(), hw_, half_.data(), hw_, hw_, hh_, {s.dx * 4, s.dy * 4}, 3,
                    4);
    s = searchPatches(refY_.data(), w_, y.data, y.rowStride, w_, h_, {s.dx * 2, s.dy * 2}, 2);
    const int dx = s.dx, dy = s.dy;

    // Luma: each sample joins with a weight that falls as it moves away from the reference, the
    // more slowly the noisier the frame
    std::fill(weight_.begin(), weight_.end(), 0);
    const int x0 = std::max(0, -dx), x1 = std::min(w_, w_ - dx);
    const int y0 = std::max(0, -dy), y1 = std::min(h_, h_ - dy);
    const float sigma = diffSigma(refY_.data(), w_, y.data, y.rowStride, x0, x1, y0, y1, dx, dy);
    const int full = std::min(std::max(params_.fullWeightDiff,
                                       static_cast<int>(std::lround(kNoiseFull * sigma))),
                              kMaxZeroWeightDiff - 1);
    const int zero = std::clamp(std::max(params_.zeroWeightDiff,
                                         static_cast<int>(std::lround(kNoiseZero * sigma))),
                                full + 1, kMaxZeroWeightDiff);
    setWeights(full, zero);
    const float noise = sigma / std::sqrt(2.f);
    noiseSum_ += noise;
    ++noiseFrames_;
    uint64_t merged = 0;
    for (int row = y0; row < y1; ++row) {
        const uint8_t* src = y.data + static_cast<ptrdiff_t>(row + dy) * y.rowStride + (x0 + dx);
        const size_t o = static_cast<size_t>(row) * w_ + x0;
        const uint8_t* ref = &refY_[o];
        uint16_t* acc = &accY_[o];
        uint8_t* sum = &weightY_[o];
        uint8_t* weight = &weight_[o];
        const int n = x1 - x0;
        uint32_t rowMerged = 0;
        for (int i = 0; i < n; ++i) {
            const int value = src[i];
            const int w = weightOf_[std::abs(value - int(ref[i]))];
            acc[i] = static_cast<uint16_t>(acc[i] + w * value);
            sum[i] = static_cast<uint8_t>(sum[i] + w);
            weight[i] = static_cast<uint8_t>(w);
            rowMerged += w;
        }
        merged += rowMerged;
    }

    // Chroma: the frame's chroma moves by half the luma shift, with the mean weight of its 2x2
    // luma block. An odd shift puts it half a sample between two, which are averaged.
    const int cdx = dx >> 1, cdy = dy >> 1;  // floor, also for negative shifts
    const int ox = dx & 1, oy = dy & 1;
    const int cx0 = std::max(0, -cdx), cx1 = std::min(cw_, cw_ - cdx - ox);
    const int cy0 = std::max(0, -cdy), cy1 = std::min(ch_, ch_ - cdy - oy);
    for (int row = cy0; row < cy1; ++row) {
        const ptrdiff_t ur = static_cast<ptrdiff_t>(row + cdy) * u.rowStride;
        const ptrdiff_t vr = static_cast<ptrdiff_t>(row + cdy) * v.rowStride;
        const uint8_t* u0 = u.data + ur + static_cast<ptrdiff_t>(cdx) * u.pixelStride;
        const uint8_t* v0 = v.data + vr + static_cast<ptrdiff_t>(cdx) * v.pixelStride;
        const uint8_t* u1 = u0 + (oy ? u.rowStride : 0);
        const uint8_t* v1 = v0 + (oy ? v.rowStride : 0);
        const uint8_t* w0 = &weight_[static_cast<size_t>(2 * row) * w_];
        const uint8_t* w1 = w0 + w_;
        const size_t o = static_cast<size_t>(row) * cw_;
        uint16_t* au = &accU_[o];
        uint16_t* av = &accV_[o];
        uint8_t* sum = &weightUV_[o];
        if (u.pixelStride == 2 && v.pixelStride == 2) {
            mergeChromaRow<2>(u0, u1, v0, v1, 2, 2, ox, w0, w1, cx0, cx1, au, av, sum);
        } else if (u.pixelStride == 1 && v.pixelStride == 1) {
            mergeChromaRow<1>(u0, u1, v0, v1, 1, 1, ox, w0, w1, cx0, cx1, au, av, sum);
        } else {
            mergeChromaRow<0>(u0, u1, v0, v1, u.pixelStride, v.pixelStride, ox, w0, w1, cx0, cx1,
                              au, av, sum);
        }
    }

    ++frames_;
    report = {dx, dy,
              static_cast<float>(merged) /
                  (static_cast<float>(kFullWeight) * static_cast<float>(w_) * h_),
              noise};
    return true;
}

// Unsharp mask of the merged luma in refY_ against a 3x3 Gaussian ([1 2 1] each way, / 16),
// edges repeated. The row pass goes to accY_, which the merge no longer needs, so the column
// pass can change refY_ in place. A pixel's threshold is the larger of sharpenThreshold and
// kCoring times the noise the merge left there, which falls with the square root of its weight
// sum: where few frames merged (motion) the frames' own noise is left alone.
void Stacker::sharpenLuma() {
    uint8_t* luma = refY_.data();
    uint16_t* rows = accY_.data();
    if (w_ < 2 || h_ < 2) return;
    const float noise = noiseFrames_ > 0 ? noiseSum_ / static_cast<float>(noiseFrames_) : 0.f;
    uint8_t core[256];
    for (int sum = 0; sum < 256; ++sum) {
        const float left =
            sum > 0 ? noise * std::sqrt(static_cast<float>(kFullWeight) / sum) : noise;
        core[sum] = static_cast<uint8_t>(
            std::clamp(static_cast<int>(std::lround(kCoring * left)), params_.sharpenThreshold,
                       255));
    }
    // Amount in 1/256
    const int amount = static_cast<int>(std::lround(params_.sharpenAmount * 256.f));
    const int limit = params_.sharpenLimit;
    for (int row = 0; row < h_; ++row) {
        const uint8_t* s = luma + static_cast<ptrdiff_t>(row) * w_;
        uint16_t* d = rows + static_cast<ptrdiff_t>(row) * w_;
        d[0] = static_cast<uint16_t>(3 * s[0] + s[1]);
        for (int x = 1; x < w_ - 1; ++x) {
            d[x] = static_cast<uint16_t>(s[x - 1] + 2 * s[x] + s[x + 1]);
        }
        d[w_ - 1] = static_cast<uint16_t>(s[w_ - 2] + 3 * s[w_ - 1]);
    }
    for (int row = 0; row < h_; ++row) {
        const uint16_t* up = rows + static_cast<ptrdiff_t>(std::max(row - 1, 0)) * w_;
        const uint16_t* mid = rows + static_cast<ptrdiff_t>(row) * w_;
        const uint16_t* down = rows + static_cast<ptrdiff_t>(std::min(row + 1, h_ - 1)) * w_;
        uint8_t* s = luma + static_cast<ptrdiff_t>(row) * w_;
        const uint8_t* sum = &weightY_[static_cast<size_t>(row) * w_];
        for (int x = 0; x < w_; ++x) {
            const int blur = (up[x] + 2 * mid[x] + down[x] + 8) >> 4;
            const int d = s[x] - blur;
            const int over = std::abs(d) - core[sum[x]];
            const int change = over > 0 ? std::min(limit, (amount * over + 128) >> 8) : 0;
            s[x] = static_cast<uint8_t>(std::clamp(s[x] + (d < 0 ? -change : change), 0, 255));
        }
    }
}

bool Stacker::finishNv21(uint8_t* out, int rotation, bool mirror) {
    if (frames_ == 0) return false;
    if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) return false;

    int ow, oh;
    outputSize(w_, h_, rotation, ow, oh);

    // The reference is no longer needed: it takes the merged luma
    normalize(accY_.data(), weightY_.data(), refY_.size(), refY_.data());
    sharpenLuma();
    transformPlane(refY_.data(), w_, h_, rotation, mirror, out, 1, ow);

    // Chroma is only averaged: colours stay as previewed
    const size_t cn = static_cast<size_t>(cw_) * ch_;
    std::vector<uint8_t> chroma(cn);
    uint8_t* vu = out + static_cast<size_t>(ow) * oh;
    normalize(accV_.data(), weightUV_.data(), cn, chroma.data());
    transformPlane(chroma.data(), cw_, ch_, rotation, mirror, vu, 2, ow);
    normalize(accU_.data(), weightUV_.data(), cn, chroma.data());
    transformPlane(chroma.data(), cw_, ch_, rotation, mirror, vu + 1, 2, ow);

    frames_ = 0;
    return true;
}

}  // namespace vstack
