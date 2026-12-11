#include "vstack.h"

#include <algorithm>
#include <cstdlib>
#include <cstring>

namespace vstack {

namespace {

struct Shift {
    int dx;
    int dy;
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

// Best translation of img against ref within radius of center, by the sum of absolute
// differences. Every candidate is compared over the same reference area, so sums compare
// directly. rowStep thins the rows for speed.
Shift search(const uint8_t* ref, int refStride, const uint8_t* img, int imgStride,
             int w, int h, Shift center, int radius, int rowStep) {
    const int mx = std::abs(center.dx) + radius;
    const int my = std::abs(center.dy) + radius;
    if (2 * mx >= w || 2 * my >= h) return center;
    const int n = w - 2 * mx;

    Shift best = center;
    uint64_t bestSum = UINT64_MAX;
    for (int dy = center.dy - radius; dy <= center.dy + radius; ++dy) {
        for (int dx = center.dx - radius; dx <= center.dx + radius; ++dx) {
            uint64_t sum = 0;
            for (int y = my; y < h - my; y += rowStep) {
                const uint8_t* a = ref + static_cast<ptrdiff_t>(y) * refStride + mx;
                const uint8_t* b = img + static_cast<ptrdiff_t>(y + dy) * imgStride + mx + dx;
                uint32_t rowSum = 0;
                for (int i = 0; i < n; ++i) {
                    rowSum += static_cast<uint32_t>(std::abs(int(a[i]) - int(b[i])));
                }
                sum += rowSum;
            }
            // Ties keep the smaller move
            const bool closer = sum == bestSum &&
                std::abs(dx) + std::abs(dy) < std::abs(best.dx) + std::abs(best.dy);
            if (sum < bestSum || closer) {
                bestSum = sum;
                best = {dx, dy};
            }
        }
    }
    return best;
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

// Adds one chroma row of the frame where its luma block was close enough. PS is the pixel
// stride when it is known at compile time (1 planar, 2 semi-planar), 0 to read it at run time;
// a known stride lets the compiler vectorise the strided loads.
template <int PS>
void mergeChromaRow(const uint8_t* su, const uint8_t* sv, int ups, int vps,
                    const uint8_t* d0, const uint8_t* d1, int t4, int from, int to, int shift,
                    uint16_t* accU, uint16_t* accV, uint8_t* count) {
    const ptrdiff_t up = PS ? PS : ups;
    const ptrdiff_t vp = PS ? PS : vps;
    for (int x = from; x < to; ++x) {
        const int block = d0[2 * x] + d0[2 * x + 1] + d1[2 * x] + d1[2 * x + 1];
        const int keep = block <= t4 ? 1 : 0;
        const ptrdiff_t sx = x + shift;
        accU[x] = static_cast<uint16_t>(accU[x] + (keep ? su[sx * up] : 0));
        accV[x] = static_cast<uint16_t>(accV[x] + (keep ? sv[sx * vp] : 0));
        count[x] = static_cast<uint8_t>(count[x] + keep);
    }
}

// acc / count rounded, through a reciprocal table
void normalize(const uint16_t* acc, const uint8_t* count, size_t n, uint8_t* out) {
    uint32_t recip[256];
    recip[0] = 0;
    for (int c = 1; c < 256; ++c) recip[c] = (65536u + c / 2) / c;
    for (size_t i = 0; i < n; ++i) {
        const uint32_t v = (acc[i] * recip[count[i]] + 32768u) >> 16;
        out[i] = static_cast<uint8_t>(v > 255 ? 255 : v);
    }
}

}  // namespace

Stacker::Stacker(int width, int height, int threshold)
    : w_(width & ~1), h_(height & ~1), cw_(w_ / 2), ch_(h_ / 2),
      hw_(w_ / 2), hh_(h_ / 2), ew_(hw_ / 4), eh_(hh_ / 4),
      threshold_(threshold) {
    const size_t n = static_cast<size_t>(w_) * h_;
    const size_t cn = static_cast<size_t>(cw_) * ch_;
    refY_.resize(n);
    refHalf_.resize(static_cast<size_t>(hw_) * hh_);
    refEighth_.resize(static_cast<size_t>(ew_) * eh_);
    half_.resize(refHalf_.size());
    eighth_.resize(refEighth_.size());
    diff_.resize(n);
    accY_.resize(n);
    countY_.resize(n);
    accU_.resize(cn);
    accV_.resize(cn);
    countUV_.resize(cn);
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
        for (int x = 0; x < w_; ++x) accY_[o + x] = src[x];
    }
    std::fill(countY_.begin(), countY_.end(), 1);
    for (int row = 0; row < ch_; ++row) {
        const uint8_t* su = u.data + static_cast<ptrdiff_t>(row) * u.rowStride;
        const uint8_t* sv = v.data + static_cast<ptrdiff_t>(row) * v.rowStride;
        const size_t o = static_cast<size_t>(row) * cw_;
        for (int x = 0; x < cw_; ++x) {
            accU_[o + x] = su[static_cast<ptrdiff_t>(x) * u.pixelStride];
            accV_[o + x] = sv[static_cast<ptrdiff_t>(x) * v.pixelStride];
        }
    }
    std::fill(countUV_.begin(), countUV_.end(), 1);
    halve(refY_.data(), w_, w_, h_, refHalf_.data());
    boxDown(refHalf_.data(), hw_, hw_, hh_, 4, refEighth_.data());
}

bool Stacker::add(const Plane& y, const Plane& u, const Plane& v, FrameReport& report) {
    if (y.pixelStride != 1 || u.pixelStride < 1 || v.pixelStride < 1) return false;
    if (frames_ >= 255) return false;

    if (frames_ == 0) {
        start(y, u, v);
        frames_ = 1;
        report = {0, 0, 1.f};
        return true;
    }

    // Coarse to fine: +-4 at 1/8 covers +-32 pixels, then +-3 at 1/2 and +-1 at full size.
    // The 1/8 step alone would leave up to 4 pixels of error, which blurs the merge.
    halve(y.data, y.rowStride, w_, h_, half_.data());
    boxDown(half_.data(), hw_, hw_, hh_, 4, eighth_.data());
    Shift s = search(refEighth_.data(), ew_, eighth_.data(), ew_, ew_, eh_, {0, 0}, 4, 1);
    s = search(refHalf_.data(), hw_, half_.data(), hw_, hw_, hh_, {s.dx * 4, s.dy * 4}, 3, 4);
    s = search(refY_.data(), w_, y.data, y.rowStride, w_, h_, {s.dx * 2, s.dy * 2}, 1, 4);
    const int dx = s.dx, dy = s.dy;

    // Luma: the frame's pixels that stay near the reference join the average
    std::fill(diff_.begin(), diff_.end(), 255);
    const int x0 = std::max(0, -dx), x1 = std::min(w_, w_ - dx);
    const int y0 = std::max(0, -dy), y1 = std::min(h_, h_ - dy);
    const int t = threshold_;
    uint64_t merged = 0;
    for (int row = y0; row < y1; ++row) {
        const uint8_t* src = y.data + static_cast<ptrdiff_t>(row + dy) * y.rowStride + (x0 + dx);
        const size_t o = static_cast<size_t>(row) * w_ + x0;
        const uint8_t* ref = &refY_[o];
        uint16_t* acc = &accY_[o];
        uint8_t* count = &countY_[o];
        uint8_t* diff = &diff_[o];
        const int n = x1 - x0;
        uint32_t rowMerged = 0;
        for (int i = 0; i < n; ++i) {
            const int value = src[i];
            const int d = std::abs(value - int(ref[i]));
            const int keep = d <= t ? 1 : 0;
            acc[i] = static_cast<uint16_t>(acc[i] + (keep ? value : 0));
            count[i] = static_cast<uint8_t>(count[i] + keep);
            diff[i] = static_cast<uint8_t>(d);
            rowMerged += keep;
        }
        merged += rowMerged;
    }

    // Chroma follows its 2x2 luma block: in when the block's mean difference is in. With an
    // odd luma shift the chroma lands half a chroma sample off, too little to see.
    const int cdx = dx >> 1, cdy = dy >> 1;
    const int cx0 = std::max(0, -cdx), cx1 = std::min(cw_, cw_ - cdx);
    const int cy0 = std::max(0, -cdy), cy1 = std::min(ch_, ch_ - cdy);
    const int t4 = 4 * t;
    for (int row = cy0; row < cy1; ++row) {
        const uint8_t* su = u.data + static_cast<ptrdiff_t>(row + cdy) * u.rowStride;
        const uint8_t* sv = v.data + static_cast<ptrdiff_t>(row + cdy) * v.rowStride;
        const uint8_t* d0 = &diff_[static_cast<size_t>(2 * row) * w_];
        const uint8_t* d1 = d0 + w_;
        const size_t o = static_cast<size_t>(row) * cw_;
        uint16_t* au = &accU_[o];
        uint16_t* av = &accV_[o];
        uint8_t* count = &countUV_[o];
        if (u.pixelStride == 2 && v.pixelStride == 2) {
            mergeChromaRow<2>(su, sv, 2, 2, d0, d1, t4, cx0, cx1, cdx, au, av, count);
        } else if (u.pixelStride == 1 && v.pixelStride == 1) {
            mergeChromaRow<1>(su, sv, 1, 1, d0, d1, t4, cx0, cx1, cdx, au, av, count);
        } else {
            mergeChromaRow<0>(su, sv, u.pixelStride, v.pixelStride, d0, d1, t4, cx0, cx1, cdx,
                              au, av, count);
        }
    }

    ++frames_;
    report = {dx, dy, static_cast<float>(merged) / (static_cast<float>(w_) * h_)};
    return true;
}

bool Stacker::finishNv21(uint8_t* out, int rotation, bool mirror) {
    if (frames_ == 0) return false;
    if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) return false;

    int ow, oh;
    outputSize(w_, h_, rotation, ow, oh);

    // The reference is no longer needed: it takes the merged luma
    normalize(accY_.data(), countY_.data(), refY_.size(), refY_.data());
    transformPlane(refY_.data(), w_, h_, rotation, mirror, out, 1, ow);

    const size_t cn = static_cast<size_t>(cw_) * ch_;
    std::vector<uint8_t> chroma(cn);
    uint8_t* vu = out + static_cast<size_t>(ow) * oh;
    normalize(accV_.data(), countUV_.data(), cn, chroma.data());
    transformPlane(chroma.data(), cw_, ch_, rotation, mirror, vu, 2, ow);
    normalize(accU_.data(), countUV_.data(), cn, chroma.data());
    transformPlane(chroma.data(), cw_, ch_, rotation, mirror, vu + 1, 2, ow);

    frames_ = 0;
    return true;
}

}  // namespace vstack
