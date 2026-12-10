// Merged Bayer to a finished photo: white balance, lens shading, directional demosaic, colour
// matrix, exposure fusion (as in the HDR+ finish), edge aware chroma denoise, halo limited
// unsharp mask, orientation.
#include <algorithm>
#include <chrono>
#include <cmath>

#include "engine.h"
#include "parallel.h"

namespace vcamplus {

namespace {

struct Image {
    std::vector<float> data;
    int width = 0;
    int height = 0;
    Image() = default;
    Image(int w, int h) : data(static_cast<size_t>(w) * h), width(w), height(h) {}
    float *row(int y) { return &data[static_cast<size_t>(y) * width]; }
    const float *row(int y) const { return &data[static_cast<size_t>(y) * width]; }
    float clamped(int x, int y) const {
        return row(std::clamp(y, 0, height - 1))[std::clamp(x, 0, width - 1)];
    }
};

enum Color { kRed = 0, kGreen = 1, kBlue = 2 };

// Colours of the 2x2 pattern in Android's SENSOR_INFO_COLOR_FILTER_ARRANGEMENT order
constexpr int kPattern[4][4] = {
        {kRed, kGreen, kGreen, kBlue},
        {kGreen, kRed, kBlue, kGreen},
        {kGreen, kBlue, kRed, kGreen},
        {kBlue, kGreen, kGreen, kRed},
};

inline int mirrored(int v, int size) {
    if (v < 0) v = -v;
    if (v >= size) v = 2 * size - 2 - v;
    return v;
}

// "Shades of gray": the 6-norm mean of each colour. The green-magenta tint is taken whole, the
// blue-amber temperature three quarters of the way from the camera's estimate.
void neutralPoint(const Image &m, const int *quad, const float *camera, float *neutral) {
    const int step = std::max(1, static_cast<int>(std::sqrt(m.width * m.height / 4 / 40000.0))) * 2;
    double sums[3] = {0, 0, 0};
    int count = 0;
    for (int y = (m.height / 10) & ~1; y + 1 < m.height * 9 / 10; y += step) {
        for (int x = (m.width / 10) & ~1; x + 1 < m.width * 9 / 10; x += step) {
            const float s[4] = {m.row(y)[x], m.row(y)[x + 1], m.row(y + 1)[x], m.row(y + 1)[x + 1]};
            if (std::max({s[0], s[1], s[2], s[3]}) >= 0.95f) continue;
            float rgb[3] = {0, 0, 0};
            for (int i = 0; i < 4; i++) rgb[quad[i]] += std::max(s[i], 0.0f);
            rgb[kGreen] *= 0.5f;
            if (rgb[kRed] + 2 * rgb[kGreen] + rgb[kBlue] < 0.008f) continue;
            for (int c = 0; c < 3; c++) {
                const double v2 = static_cast<double>(rgb[c]) * rgb[c];
                sums[c] += v2 * v2 * v2;
            }
            count++;
        }
    }
    if (count < 500 || sums[0] <= 0 || sums[1] <= 0 || sums[2] <= 0) return;
    const double green = std::pow(sums[kGreen], 1.0 / 6);
    const double red = std::pow(sums[kRed], 1.0 / 6) / green;
    const double blue = std::pow(sums[kBlue], 1.0 / 6) / green;
    const double tint = -(std::log(red) + std::log(blue)) / 2;
    double temperature = (std::log(blue) - std::log(red)) / 2;
    if (camera[0] > 0 && camera[2] > 0) {
        const double own = (std::log(camera[2] / camera[1]) - std::log(camera[0] / camera[1])) / 2;
        temperature = own + 0.75 * (temperature - own);
    }
    neutral[0] = static_cast<float>(std::clamp(std::exp(-tint - temperature), 0.2, 5.0));
    neutral[1] = 1.0f;
    neutral[2] = static_cast<float>(std::clamp(std::exp(-tint + temperature), 0.2, 5.0));
}

// Lens shading gain of channel (R, G on red rows, G on blue rows, B) at a full frame position
float shadingGain(const VcamParams &p, int channel, int x, int y) {
    const int columns = static_cast<int>(p.shading_columns);
    const int rows = static_cast<int>(p.shading_rows);
    const float u = x * (columns - 1.0f) / std::max<float>(p.full_width - 1.0f, 1.0f);
    const float v = y * (rows - 1.0f) / std::max<float>(p.full_height - 1.0f, 1.0f);
    const int c = std::clamp(static_cast<int>(u), 0, columns - 2);
    const int r = std::clamp(static_cast<int>(v), 0, rows - 2);
    const float fu = u - c;
    const float fv = v - r;
    auto at = [&](int i, int j) { return p.shading[(j * columns + i) * 4 + channel]; };
    return (at(c, r) * (1 - fu) + at(c + 1, r) * fu) * (1 - fv) +
           (at(c, r + 1) * (1 - fu) + at(c + 1, r + 1) * fu) * fv;
}

// White balance, clipping, then shading: a clipped corner was as bright as the sensor goes there
void balance(const VcamParams &p, const int *quad, const float *neutral, Image &m) {
    float gain[3];
    float smallest = 1e9f;
    for (int c = 0; c < 3; c++) {
        gain[c] = 1.0f / neutral[c];
        smallest = std::min(smallest, gain[c]);
    }
    for (float &g : gain) g /= smallest;
    const bool shaded = p.shading != nullptr && p.shading_columns >= 2 && p.shading_rows >= 2;
    int channel[4];
    for (int i = 0; i < 4; i++) {
        channel[i] = quad[i] == kRed ? 0 : quad[i] == kBlue ? 3 : quad[i ^ 1] == kRed ? 1 : 2;
    }
    parallelFor(m.height, [&](int y) {
        float *row = m.row(y);
        for (int x = 0; x < m.width; x++) {
            const int q = (y & 1) * 2 + (x & 1);
            float v = std::clamp(row[x] * gain[quad[q]], 0.0f, 1.0f);
            if (shaded) v *= shadingGain(p, channel[q], x + p.crop_x, y + p.crop_y);
            row[x] = v;
        }
    });
}

// Green along whichever direction is smoother, red and blue through their difference to green
void demosaic(const Image &m, const int *quad, Image *rgb) {
    const int w = m.width;
    const int h = m.height;
    for (int c = 0; c < 3; c++) rgb[c] = Image(w, h);
    auto at = [&](int x, int y) { return m.row(mirrored(y, h))[mirrored(x, w)]; };
    auto colorAt = [&](int x, int y) { return quad[(y & 1) * 2 + (x & 1)]; };

    Image &green = rgb[kGreen];
    parallelFor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            const float c = at(x, y);
            if (colorAt(x, y) == kGreen) {
                green.row(y)[x] = c;
                continue;
            }
            const float l = at(x - 1, y), r = at(x + 1, y), u = at(x, y - 1), d = at(x, y + 1);
            const float lapH = 2 * c - at(x - 2, y) - at(x + 2, y);
            const float lapV = 2 * c - at(x, y - 2) - at(x, y + 2);
            const float horizontal = (l + r) * 0.5f + lapH * 0.25f;
            const float vertical = (u + d) * 0.5f + lapV * 0.25f;
            const float dh = std::fabs(l - r) + std::fabs(lapH) + 1e-4f;
            const float dv = std::fabs(u - d) + std::fabs(lapV) + 1e-4f;
            const float wh = 1.0f / (dh * dh);
            const float wv = 1.0f / (dv * dv);
            green.row(y)[x] = std::max((horizontal * wh + vertical * wv) / (wh + wv), 0.0f);
        }
    });
    auto difference = [&](int x, int y) {
        const int mx = mirrored(x, w);
        const int my = mirrored(y, h);
        return m.row(my)[mx] - green.row(my)[mx];
    };
    parallelFor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            const int color = colorAt(x, y);
            const float g = green.row(y)[x];
            if (color == kGreen) {
                const int horizontal = colorAt(x + 1, y);
                const float row = g + 0.5f * (difference(x - 1, y) + difference(x + 1, y));
                const float column = g + 0.5f * (difference(x, y - 1) + difference(x, y + 1));
                rgb[horizontal].row(y)[x] = std::max(row, 0.0f);
                rgb[kRed + kBlue - horizontal].row(y)[x] = std::max(column, 0.0f);
            } else {
                // The other colour lies on the diagonals: prefer the one with the flatter green
                const float a = difference(x - 1, y - 1), b = difference(x + 1, y + 1);
                const float c = difference(x + 1, y - 1), d = difference(x - 1, y + 1);
                const float first = std::fabs(a - b) + 1e-4f;
                const float second = std::fabs(c - d) + 1e-4f;
                const float w1 = 1.0f / (first * first);
                const float w2 = 1.0f / (second * second);
                const float other = ((a + b) * w1 + (c + d) * w2) * 0.5f / (w1 + w2);
                rgb[color].row(y)[x] = m.row(y)[x];
                rgb[kRed + kBlue - color].row(y)[x] = std::max(g + other, 0.0f);
            }
        }
    });
}

inline float encode(float v) {
    return v <= 0.0031308f ? 12.92f * v : 1.055f * std::pow(v, 1 / 2.4f) - 0.055f;
}

inline float decode(float v) {
    return v <= 0.04045f ? v / 12.92f : std::pow((v + 0.055f) / 1.055f, 2.4f);
}

inline float shoulder(float v) {
    return v <= 0.6f ? v : 0.6f + 0.4f * (1 - std::exp(-(v - 0.6f) / 0.4f));
}

Image halve(const Image &src) {
    static constexpr float kKernel[5] = {1 / 16.f, 4 / 16.f, 6 / 16.f, 4 / 16.f, 1 / 16.f};
    const int w = (src.width + 1) / 2;
    const int h = (src.height + 1) / 2;
    Image tmp(w, src.height);
    parallelFor(src.height, [&](int y) {
        for (int x = 0; x < w; x++) {
            float sum = 0;
            for (int k = 0; k < 5; k++) sum += kKernel[k] * src.clamped(2 * x + k - 2, y);
            tmp.row(y)[x] = sum;
        }
    });
    Image out(w, h);
    parallelFor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            float sum = 0;
            for (int k = 0; k < 5; k++) sum += kKernel[k] * tmp.clamped(x, 2 * y + k - 2);
            out.row(y)[x] = sum;
        }
    });
    return out;
}

// Bilinear enlargement of a halved image back to width x height
inline float enlarged(const Image &small, int x, int y) {
    const float u = x * 0.5f;
    const float v = y * 0.5f;
    const int i = static_cast<int>(u);
    const int j = static_cast<int>(v);
    const float fu = u - i;
    const float fv = v - j;
    return (small.clamped(i, j) * (1 - fu) + small.clamped(i + 1, j) * fu) * (1 - fv) +
           (small.clamped(i, j + 1) * (1 - fu) + small.clamped(i + 1, j + 1) * fu) * fv;
}

// Blends two exposures of one image level by level (Mertens et al.), weighted to mid gray
Image fuse(Image dark, Image bright) {
    Image weight(dark.width, dark.height);
    parallelFor(dark.height, [&](int y) {
        for (int x = 0; x < dark.width; x++) {
            const float a = dark.row(y)[x] - 0.5f;
            const float b = bright.row(y)[x] - 0.5f;
            const float wa = std::exp(-a * a / 0.08f) + 1e-6f;
            const float wb = std::exp(-b * b / 0.08f) + 1e-6f;
            weight.row(y)[x] = wa / (wa + wb);
        }
    });
    std::vector<Image> bands;
    std::vector<Image> weights;
    while (std::min(dark.width, dark.height) > 16) {
        Image smallDark = halve(dark);
        Image smallBright = halve(bright);
        Image band(dark.width, dark.height);
        parallelFor(dark.height, [&](int y) {
            for (int x = 0; x < dark.width; x++) {
                const float w = weight.row(y)[x];
                band.row(y)[x] = (dark.row(y)[x] - enlarged(smallDark, x, y)) * w +
                                 (bright.row(y)[x] - enlarged(smallBright, x, y)) * (1 - w);
            }
        });
        Image smallWeight = halve(weight);
        bands.push_back(std::move(band));
        dark = std::move(smallDark);
        bright = std::move(smallBright);
        weight = std::move(smallWeight);
    }
    Image result(dark.width, dark.height);
    for (size_t i = 0; i < result.data.size(); i++) {
        result.data[i] = dark.data[i] * weight.data[i] + bright.data[i] * (1 - weight.data[i]);
    }
    for (auto band = bands.rbegin(); band != bands.rend(); ++band) {
        parallelFor(band->height, [&](int y) {
            for (int x = 0; x < band->width; x++) band->row(y)[x] += enlarged(result, x, y);
        });
        result = std::move(*band);
    }
    return result;
}

// Exposure, then local tone mapping on the luminance; colours keep their ratios.
// Returns the exposure change in stops.
float toneMap(Image *rgb, bool night) {
    const int w = rgb[0].width;
    const int h = rgb[0].height;
    Image lum(w, h);
    parallelFor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            lum.row(y)[x] = std::max(0.2126f * rgb[0].row(y)[x] + 0.7152f * rgb[1].row(y)[x] +
                                             0.0722f * rgb[2].row(y)[x], 1e-6f);
        }
    });
    double logs = 0;
    int count = 0;
    for (size_t i = 0; i < lum.data.size(); i += 97) {
        logs += std::log2(lum.data[i] + 1e-4f);
        count++;
    }
    // Night stays darker than day but may be lifted further
    const float key = night ? 0.11f : 0.18f;
    const float stops = std::clamp(std::log2(key) - static_cast<float>(logs / count), -1.0f,
                                   night ? 3.0f : 1.5f);
    const float gain = std::pow(2.0f, stops);
    const float boost = night ? 2.8f : 2.0f;
    Image dark(w, h);
    Image bright(w, h);
    parallelFor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            const float v = lum.row(y)[x] * gain;
            dark.row(y)[x] = encode(shoulder(v * 0.8f));
            bright.row(y)[x] = encode(shoulder(v * boost));
        }
    });
    const Image fused = fuse(std::move(dark), std::move(bright));
    parallelFor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            const float target = decode(std::clamp(fused.row(y)[x], 0.0f, 1.0f));
            const float ratio = target / lum.row(y)[x];
            float c[3] = {rgb[0].row(y)[x] * ratio, rgb[1].row(y)[x] * ratio,
                          rgb[2].row(y)[x] * ratio};
            // Too bright a colour for the display: towards white, keeping the luminance
            const float most = std::max({c[0], c[1], c[2]});
            if (most > 1) {
                const float t = target >= 1 ? 0.0f : (1 - target) / (most - target);
                for (float &v : c) v = target + (v - target) * t;
            }
            for (int k = 0; k < 3; k++) {
                const float e = encode(std::clamp(c[k], 0.0f, 1.0f));
                rgb[k].row(y)[x] = e + 0.2f * e * (1 - e) * (2 * e - 1);
            }
        }
    });
    return stops;
}

Image boxBlur(const Image &src, int r) {
    Image tmp(src.width, src.height);
    const float scale = 1.0f / (2 * r + 1);
    parallelFor(src.height, [&](int y) {
        float sum = 0;
        for (int x = -r; x <= r; x++) sum += src.clamped(x, y);
        for (int x = 0; x < src.width; x++) {
            tmp.row(y)[x] = sum * scale;
            sum += src.clamped(x + r + 1, y) - src.clamped(x - r, y);
        }
    });
    Image out(src.width, src.height);
    parallelFor(src.width, [&](int x) {
        float sum = 0;
        for (int y = -r; y <= r; y++) sum += tmp.clamped(x, y);
        for (int y = 0; y < src.height; y++) {
            out.row(y)[x] = sum * scale;
            sum += tmp.clamped(x, y + r + 1) - tmp.clamped(x, y - r);
        }
    });
    return out;
}

// Guided filter (He et al.): smooths target but keeps the edges of guide
Image guided(const Image &guide, const Image &target, int r, float epsilon) {
    Image product(guide.width, guide.height);
    Image square(guide.width, guide.height);
    for (size_t i = 0; i < guide.data.size(); i++) {
        product.data[i] = guide.data[i] * target.data[i];
        square.data[i] = guide.data[i] * guide.data[i];
    }
    const Image meanGuide = boxBlur(guide, r);
    const Image meanTarget = boxBlur(target, r);
    const Image meanProduct = boxBlur(product, r);
    const Image meanSquare = boxBlur(square, r);
    Image a(guide.width, guide.height);
    Image b(guide.width, guide.height);
    for (size_t i = 0; i < guide.data.size(); i++) {
        const float variance = meanSquare.data[i] - meanGuide.data[i] * meanGuide.data[i];
        const float covariance = meanProduct.data[i] - meanGuide.data[i] * meanTarget.data[i];
        a.data[i] = covariance / (std::max(variance, 0.0f) + epsilon);
        b.data[i] = meanTarget.data[i] - a.data[i] * meanGuide.data[i];
    }
    const Image meanA = boxBlur(a, r);
    const Image meanB = boxBlur(b, r);
    Image out(guide.width, guide.height);
    for (size_t i = 0; i < guide.data.size(); i++) {
        out.data[i] = meanA.data[i] * guide.data[i] + meanB.data[i];
    }
    return out;
}

void render(const VcamParams &p, Image *rgb, bool night, uint8_t *out, uint32_t stride) {
    const int w = rgb[0].width;
    const int h = rgb[0].height;
    Image luma(w, h);
    parallelFor(h, [&](int y) {
        for (int x = 0; x < w; x++) {
            luma.row(y)[x] = 0.299f * rgb[0].row(y)[x] + 0.587f * rgb[1].row(y)[x] +
                             0.114f * rgb[2].row(y)[x];
        }
    });
    // Colour differences at half size, smoothed along the edges of the brightness
    const int hw = w / 2;
    const int hh = h / 2;
    Image guide(hw, hh);
    Image blue(hw, hh);
    Image red(hw, hh);
    parallelFor(hh, [&](int y) {
        for (int x = 0; x < hw; x++) {
            float l = 0, b = 0, r = 0;
            for (int j = 0; j < 2; j++) {
                for (int i = 0; i < 2; i++) {
                    const float v = luma.row(2 * y + j)[2 * x + i];
                    l += v;
                    b += rgb[2].row(2 * y + j)[2 * x + i] - v;
                    r += rgb[0].row(2 * y + j)[2 * x + i] - v;
                }
            }
            guide.row(y)[x] = l * 0.25f;
            blue.row(y)[x] = b * 0.25f;
            red.row(y)[x] = r * 0.25f;
        }
    });
    const int radius = night ? 6 : 3;
    const float epsilon = night ? 0.002f : 0.0005f;
    blue = guided(guide, blue, radius, epsilon);
    red = guided(guide, red, radius, epsilon);
    for (int c = 0; c < 3; c++) rgb[c] = Image();

    const Image wide = boxBlur(luma, 3);
    const float amountFine = night ? 0.4f : 0.8f;
    const float amountMid = night ? 0.15f : 0.25f;
    const float threshold = night ? 0.012f : 0.005f;
    auto core = [threshold](float d) {
        return d * std::clamp((std::fabs(d) - threshold) / threshold, 0.0f, 1.0f);
    };

    const bool turned = p.rotation % 180 == 90;
    const int outWidth = turned ? h : w;
    const int outHeight = turned ? w : h;
    parallelFor(outHeight, [&](int oy) {
        uint8_t *row = out + static_cast<size_t>(oy) * stride;
        for (int ox = 0; ox < outWidth; ox++) {
            const int mx = p.mirror ? outWidth - 1 - ox : ox;
            int x = mx;
            int y = oy;
            switch (p.rotation % 360) {
                case 90: x = oy; y = h - 1 - mx; break;
                case 180: x = w - 1 - mx; y = h - 1 - oy; break;
                case 270: x = w - 1 - oy; y = mx; break;
                default: break;
            }
            const float l = luma.row(y)[x];
            float blur = 0, low = l, high = l;
            for (int j = -1; j <= 1; j++) {
                for (int i = -1; i <= 1; i++) {
                    const float v = luma.clamped(x + i, y + j);
                    blur += v * static_cast<float>((2 - std::abs(i)) * (2 - std::abs(j)));
                    low = std::min(low, v);
                    high = std::max(high, v);
                }
            }
            blur /= 16.0f;
            float sharp = l + amountFine * core(l - blur) + amountMid * core(blur - wide.row(y)[x]);
            // Overshoot is what shows as halos: allow only a little past the neighbours
            const float room = (high - low) * 0.15f;
            sharp = std::clamp(sharp, low - room, high + room);

            const float cb = enlarged(blue, x, y);
            const float cr = enlarged(red, x, y);
            const float r = sharp + cr;
            const float b = sharp + cb;
            const float g = (sharp - 0.299f * r - 0.114f * b) / 0.587f;
            uint8_t *px = row + ox * 4;
            px[0] = static_cast<uint8_t>(std::clamp(r, 0.0f, 1.0f) * 255 + 0.5f);
            px[1] = static_cast<uint8_t>(std::clamp(g, 0.0f, 1.0f) * 255 + 0.5f);
            px[2] = static_cast<uint8_t>(std::clamp(b, 0.0f, 1.0f) * 255 + 0.5f);
            px[3] = 255;
        }
    });
}

}  // namespace

bool finish(const VcamParams &p, Merged &merged, uint8_t *out, uint32_t stride,
            VcamReport &report) {
    const bool turned = p.rotation % 180 == 90;
    if (out == nullptr || p.cfa < 0 || p.cfa > 3 || merged.mosaic.empty() ||
        stride < static_cast<uint32_t>(turned ? merged.height : merged.width) * 4) {
        return false;
    }
    const auto started = std::chrono::steady_clock::now();
    const int *quad = kPattern[p.cfa];
    Image mosaic;
    mosaic.width = merged.width;
    mosaic.height = merged.height;
    mosaic.data = std::move(merged.mosaic);

    float neutral[3] = {1, 1, 1};
    const bool known = p.camera_neutral[0] > 0 && p.camera_neutral[1] > 0 && p.camera_neutral[2] > 0;
    if (known) std::copy(p.camera_neutral, p.camera_neutral + 3, neutral);
    if (p.own_white_balance != 0 || !known) {
        neutralPoint(mosaic, quad, p.camera_neutral, neutral);
    }
    balance(p, quad, neutral, mosaic);

    Image rgb[3];
    demosaic(mosaic, quad, rgb);
    mosaic = Image();

    const float *m = p.color_matrix;
    if (std::any_of(m, m + 9, [](float v) { return v != 0; })) {
        parallelFor(rgb[0].height, [&](int y) {
            float *r = rgb[0].row(y);
            float *g = rgb[1].row(y);
            float *b = rgb[2].row(y);
            for (int x = 0; x < rgb[0].width; x++) {
                const float red = r[x], green = g[x], blue = b[x];
                r[x] = std::max(m[0] * red + m[1] * green + m[2] * blue, 0.0f);
                g[x] = std::max(m[3] * red + m[4] * green + m[5] * blue, 0.0f);
                b[x] = std::max(m[6] * red + m[7] * green + m[8] * blue, 0.0f);
            }
        });
    }
    const bool night = p.style == 1;
    const float stops = toneMap(rgb, night);
    render(p, rgb, night, out, stride);

    report.frames = merged.frames;
    report.reference = merged.reference;
    std::copy(neutral, neutral + 3, report.neutral);
    report.exposure_stops = stops;
    report.merge_ms = merged.mergeMs;
    report.develop_ms = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - started).count();
    return true;
}

}  // namespace vcamplus
