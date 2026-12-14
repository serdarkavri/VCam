// samfit: how far a Vcam photo is from a Samsung Camera photo of the same scene.
//
// Sam Engine (ROADMAP Faz 12) learns the stock camera's colour and tone from its photos only: no
// Samsung code is read or copied. This tool aligns a pair, collects the flat patches both photos
// share, and reports the tone curve, the white balance, the saturation and the colour error
// between them. With --samples the patches go to a CSV file for the fit (12.2).
//
// Build and run in Termux (libjpeg-turbo):
//   clang++ -O2 -std=c++17 -o $CLAUDE_JOB_DIR/tmp/samfit tools/samfit/samfit.cpp -ljpeg
//   samfit SAMSUNG.jpg VCAM.jpg [--view side.jpg] [--samples pair.csv]
//   samfit fit SCENE1.csv SCENE2.csv ...     (one camera side, see fitMain)
// --view writes three panels: Samsung with the patches used (green) and dropped as moved (red),
// the Vcam photo warped onto it, and a checkerboard of the two to judge the alignment.

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

// jpeglib.h needs FILE and size_t declared before it
#include <jpeglib.h>
#include <setjmp.h>

namespace {

// Both photos are decoded at a quarter of their size: enough for patch means, and quick
constexpr int DECODE_DENOM = 4;
// Patch side in decoded Samsung pixels (64 pixels of the full photo)
constexpr int BLOCK = 16;
// A patch is flat when the luma spread inside it is at most this, in 8-bit units
constexpr float FLAT_SPREAD = 8.f;
constexpr int CLIPPED = 250;
constexpr float DARKEST = 3.f;
// Lab chroma below which a Samsung patch counts as neutral, and above which as coloured
constexpr float NEUTRAL_CHROMA = 5.f;
constexpr float COLOURED_CHROMA = 12.f;

struct Rgb {
    int w = 0, h = 0;
    std::vector<uint8_t> px;
    const uint8_t* at(int x, int y) const { return &px[(size_t(y) * w + x) * 3]; }
    uint8_t* at(int x, int y) { return &px[(size_t(y) * w + x) * 3]; }
};

struct Gray {
    int w = 0, h = 0;
    std::vector<float> v;
    float at(int x, int y) const { return v[size_t(y) * w + x]; }
};

struct JpegError {
    jpeg_error_mgr mgr;
    jmp_buf jump;
};

void onJpegError(j_common_ptr info) {
    longjmp(reinterpret_cast<JpegError*>(info->err)->jump, 1);
}

struct ExifMeta {
    int orientation = 1;
    int iso = 0;
    double exposureSec = 0.0;
    std::string software;
};

// Parses orientation, software, ISO and exposure time from an APP1 Exif block
bool parseExif(const uint8_t* d, unsigned n, ExifMeta& meta) {
    if (n < 14 || memcmp(d, "Exif\0\0", 6) != 0) return false;
    const uint8_t* t = d + 6;
    const unsigned len = n - 6;
    const bool le = t[0] == 'I';
    auto u16 = [&](unsigned o) -> unsigned {
        if (o + 2 > len) return 0;
        return le ? t[o] | t[o + 1] << 8 : t[o] << 8 | t[o + 1];
    };
    auto u32 = [&](unsigned o) -> unsigned {
        if (o + 4 > len) return 0;
        return le ? t[o] | t[o + 1] << 8 | t[o + 2] << 16 | unsigned(t[o + 3]) << 24
                  : unsigned(t[o]) << 24 | t[o + 1] << 16 | t[o + 2] << 8 | t[o + 3];
    };
    const unsigned ifd = u32(4);
    const unsigned count = u16(ifd);
    unsigned exifIfd = 0;
    for (unsigned i = 0; i < count; i++) {
        const unsigned e = ifd + 2 + i * 12;
        if (e + 12 > len) break;
        const unsigned tag = u16(e);
        if (tag == 0x0112) {
            const unsigned o = u16(e + 8);
            meta.orientation = o >= 1 && o <= 8 ? int(o) : 1;
        } else if (tag == 0x0131) {
            const unsigned cnt = u32(e + 4);
            const unsigned off = cnt <= 4 ? e + 8 : u32(e + 8);
            if (cnt > 0 && off + cnt <= len) {
                meta.software.assign(reinterpret_cast<const char*>(t + off), cnt);
                while (!meta.software.empty() &&
                       (meta.software.back() == '\0' || meta.software.back() == ' ')) {
                    meta.software.pop_back();
                }
            }
        } else if (tag == 0x8769) {
            exifIfd = u32(e + 8);
        }
    }
    if (exifIfd > 0 && exifIfd + 2 <= len) {
        const unsigned ecount = u16(exifIfd);
        for (unsigned i = 0; i < ecount; i++) {
            const unsigned e = exifIfd + 2 + i * 12;
            if (e + 12 > len) break;
            const unsigned tag = u16(e);
            if (tag == 0x8827) {
                meta.iso = int(u16(e + 8));
            } else if (tag == 0x829A) {
                const unsigned off = u32(e + 8);
                if (off + 8 <= len) {
                    const unsigned num = u32(off);
                    const unsigned den = u32(off + 4);
                    if (den > 0) meta.exposureSec = double(num) / double(den);
                }
            }
        }
    }
    return true;
}

bool readJpeg(const char* path, Rgb& out, ExifMeta& meta, int& fullW, int& fullH) {
    FILE* f = fopen(path, "rb");
    if (!f) return false;
    jpeg_decompress_struct info;
    JpegError err;
    info.err = jpeg_std_error(&err.mgr);
    err.mgr.error_exit = onJpegError;
    if (setjmp(err.jump)) {
        jpeg_destroy_decompress(&info);
        fclose(f);
        return false;
    }
    jpeg_create_decompress(&info);
    jpeg_stdio_src(&info, f);
    jpeg_save_markers(&info, JPEG_APP0 + 1, 0xffff);
    jpeg_read_header(&info, TRUE);
    meta = ExifMeta{};
    for (jpeg_saved_marker_ptr m = info.marker_list; m; m = m->next) {
        if (parseExif(m->data, m->data_length, meta)) break;
    }
    fullW = int(info.image_width);
    fullH = int(info.image_height);
    info.scale_num = 1;
    info.scale_denom = DECODE_DENOM;
    info.out_color_space = JCS_RGB;
    jpeg_start_decompress(&info);
    out.w = int(info.output_width);
    out.h = int(info.output_height);
    out.px.resize(size_t(out.w) * out.h * 3);
    while (info.output_scanline < info.output_height) {
        JSAMPROW row = out.at(0, int(info.output_scanline));
        jpeg_read_scanlines(&info, &row, 1);
    }
    jpeg_finish_decompress(&info);
    jpeg_destroy_decompress(&info);
    fclose(f);
    return true;
}

bool writeJpeg(const char* path, Rgb& im) {
    FILE* f = fopen(path, "wb");
    if (!f) return false;
    jpeg_compress_struct info;
    jpeg_error_mgr err;
    info.err = jpeg_std_error(&err);
    jpeg_create_compress(&info);
    jpeg_stdio_dest(&info, f);
    info.image_width = unsigned(im.w);
    info.image_height = unsigned(im.h);
    info.input_components = 3;
    info.in_color_space = JCS_RGB;
    jpeg_set_defaults(&info);
    jpeg_set_quality(&info, 90, TRUE);
    jpeg_start_compress(&info, TRUE);
    while (info.next_scanline < info.image_height) {
        JSAMPROW row = im.at(0, int(info.next_scanline));
        jpeg_write_scanlines(&info, &row, 1);
    }
    jpeg_finish_compress(&info);
    jpeg_destroy_compress(&info);
    fclose(f);
    return true;
}

// Turns the stored pixels upright, as the Exif orientation says
Rgb upright(const Rgb& s, int o) {
    if (o == 1) return s;
    const bool swap = o >= 5;
    Rgb d;
    d.w = swap ? s.h : s.w;
    d.h = swap ? s.w : s.h;
    d.px.resize(s.px.size());
    for (int y = 0; y < d.h; y++) {
        for (int x = 0; x < d.w; x++) {
            int sx, sy;
            switch (o) {
                case 2: sx = s.w - 1 - x; sy = y; break;
                case 3: sx = s.w - 1 - x; sy = s.h - 1 - y; break;
                case 4: sx = x; sy = s.h - 1 - y; break;
                case 5: sx = y; sy = x; break;
                case 6: sx = y; sy = s.h - 1 - x; break;
                case 7: sx = s.w - 1 - y; sy = s.h - 1 - x; break;
                default: sx = s.w - 1 - y; sy = x; break;
            }
            memcpy(d.at(x, y), s.at(sx, sy), 3);
        }
    }
    return d;
}

float luma(const float* p) { return 0.299f * p[0] + 0.587f * p[1] + 0.114f * p[2]; }
float luma(const uint8_t* p) { return 0.299f * p[0] + 0.587f * p[1] + 0.114f * p[2]; }

bool sample(const Rgb& im, float x, float y, float out[3]) {
    if (x < 0 || y < 0 || x >= im.w - 1 || y >= im.h - 1) return false;
    const int x0 = int(x), y0 = int(y);
    const float fx = x - x0, fy = y - y0;
    const uint8_t* a = im.at(x0, y0);
    const uint8_t* b = im.at(x0 + 1, y0);
    const uint8_t* c = im.at(x0, y0 + 1);
    const uint8_t* d = im.at(x0 + 1, y0 + 1);
    for (int k = 0; k < 3; k++) {
        out[k] = (a[k] * (1 - fx) + b[k] * fx) * (1 - fy) + (c[k] * (1 - fx) + d[k] * fx) * fy;
    }
    return true;
}

// Luma averaged down to w pixels wide
Gray shrink(const Rgb& s, int w) {
    Gray g;
    g.w = w;
    g.h = std::max(1, int(std::lround(double(s.h) * w / s.w)));
    g.v.assign(size_t(g.w) * g.h, 0.f);
    std::vector<int> n(g.v.size(), 0);
    for (int y = 0; y < s.h; y++) {
        const int gy = std::min(g.h - 1, y * g.h / s.h);
        for (int x = 0; x < s.w; x++) {
            const size_t i = size_t(gy) * g.w + std::min(g.w - 1, x * g.w / s.w);
            g.v[i] += luma(s.at(x, y));
            n[i]++;
        }
    }
    for (size_t i = 0; i < g.v.size(); i++) g.v[i] /= std::max(1, n[i]);
    return g;
}

// Gradient magnitude after a 3x3 blur: tone curves differ between the two cameras, edges do not
Gray edges(const Gray& g) {
    Gray b = g;
    for (int y = 1; y < g.h - 1; y++) {
        for (int x = 1; x < g.w - 1; x++) {
            float s = 0;
            for (int dy = -1; dy <= 1; dy++)
                for (int dx = -1; dx <= 1; dx++) s += g.at(x + dx, y + dy);
            b.v[size_t(y) * g.w + x] = s / 9;
        }
    }
    Gray e;
    e.w = g.w;
    e.h = g.h;
    e.v.assign(g.v.size(), 0.f);
    for (int y = 1; y < g.h - 1; y++) {
        for (int x = 1; x < g.w - 1; x++) {
            const float gx = b.at(x + 1, y) - b.at(x - 1, y);
            const float gy = b.at(x, y + 1) - b.at(x, y - 1);
            e.v[size_t(y) * g.w + x] = std::sqrt(gx * gx + gy * gy);
        }
    }
    return e;
}

// Where a Samsung point lands in the Vcam photo. Coordinates are in widths of each photo. The
// Samsung point is mirrored if asked, turned and scaled about the Samsung centre, and that centre
// lands on (cx, cy).
struct Pose {
    double scale = 1, angle = 0, cx = 0.5, cy = 0;
    // Samsung height in widths
    double hs = 0;
    bool mirror = false;
    double match = -2;
    double ca = 1, sa = 0;

    void update() {
        ca = std::cos(angle) * scale;
        sa = std::sin(angle) * scale;
    }

    void map(double u, double v, double& ou, double& ov) const {
        if (mirror) u = 1 - u;
        const double du = u - 0.5, dv = v - hs / 2;
        ou = ca * du - sa * dv + cx;
        ov = sa * du + ca * dv + cy;
    }
};

constexpr double DEGREE = 3.14159265358979 / 180;

// Correlation of the two edge maps under a pose, both maps the same width
double score(const Gray& gs, const Gray& gv, const Pose& p) {
    const int width = gs.w;
    double ss = 0, sv = 0, sss = 0, svv = 0, ssv = 0;
    long n = 0, total = 0;
    for (int j = 1; j < gs.h - 1; j++) {
        for (int i = 1; i < width - 1; i++) {
            total++;
            double u, v;
            p.map((i + 0.5) / width, (j + 0.5) / width, u, v);
            const float x = float(u * width - 0.5), y = float(v * width - 0.5);
            if (x < 0 || y < 0 || x >= gv.w - 1 || y >= gv.h - 1) continue;
            const int x0 = int(x), y0 = int(y);
            const float fx = x - x0, fy = y - y0;
            const double b = (gv.at(x0, y0) * (1 - fx) + gv.at(x0 + 1, y0) * fx) * (1 - fy) +
                             (gv.at(x0, y0 + 1) * (1 - fx) + gv.at(x0 + 1, y0 + 1) * fx) * fy;
            const double a = gs.at(i, j);
            ss += a;
            sv += b;
            sss += a * a;
            svv += b * b;
            ssv += a * b;
            n++;
        }
    }
    if (n < total * 0.35) return -2;
    const double cov = ssv - ss * sv / n, va = sss - ss * ss / n, vb = svv - sv * sv / n;
    if (va <= 0 || vb <= 0) return -2;
    return cov / std::sqrt(va * vb);
}

void refine(Pose& best, const Gray& gs, const Gray& gv, double scaleStep, double angleStep,
            int angleRange, double shiftStep) {
    const Pose start = best;
    best.match = score(gs, gv, best);
    for (int k = -4; k <= 4; k++) {
        for (int a = -angleRange; a <= angleRange; a++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dx = -3; dx <= 3; dx++) {
                    Pose p = start;
                    p.scale = start.scale * (1 + k * scaleStep);
                    p.angle = start.angle + a * angleStep;
                    p.cx = start.cx + dx * shiftStep;
                    p.cy = start.cy + dy * shiftStep;
                    p.update();
                    p.match = score(gs, gv, p);
                    if (p.match > best.match) best = p;
                }
            }
        }
    }
}

// The two photos may differ in field of view, framing, tilt and mirroring: a brute search on
// small edge maps, then two finer passes
Pose align(const Rgb& s, const Rgb& v) {
    constexpr int COARSE = 48;
    const Gray sc = edges(shrink(s, COARSE)), vc = edges(shrink(v, COARSE));
    const double hs = double(s.h) / s.w, hv = double(v.h) / v.w;
    Pose best;
    for (int m = 0; m < 2; m++) {
        for (double scale = 0.6; scale <= 1.6; scale *= 1.03) {
            for (int a = -2; a <= 2; a++) {
                for (int dy = -9; dy <= 9; dy++) {
                    for (int dx = -9; dx <= 9; dx++) {
                        Pose p;
                        p.hs = hs;
                        p.scale = scale;
                        p.angle = a * 3 * DEGREE;
                        p.cx = 0.5 + double(dx) / COARSE;
                        p.cy = hv / 2 + double(dy) / COARSE;
                        p.mirror = m == 1;
                        p.update();
                        p.match = score(sc, vc, p);
                        if (p.match > best.match) best = p;
                    }
                }
            }
        }
    }
    refine(best, edges(shrink(s, 128)), edges(shrink(v, 128)), 0.005, 0.75 * DEGREE, 2,
           1 / 128.0);
    refine(best, edges(shrink(s, 256)), edges(shrink(v, 256)), 0.0025, 0.25 * DEGREE, 1,
           0.5 / 256);
    return best;
}

struct Lab {
    float L, a, b;
    float chroma() const { return std::hypot(a, b); }
    float hue() const {
        const float h = std::atan2(b, a) * 57.29578f;
        return h < 0 ? h + 360 : h;
    }
};

float linear(float c8) {
    const float c = c8 / 255;
    return c <= 0.04045f ? c / 12.92f : std::pow((c + 0.055f) / 1.055f, 2.4f);
}

float encode(float l) {
    l = std::min(1.f, std::max(0.f, l));
    return 255 * (l <= 0.0031308f ? l * 12.92f : 1.055f * std::pow(l, 1 / 2.4f) - 0.055f);
}

Lab toLab(const float* rgb) {
    const float r = linear(rgb[0]), g = linear(rgb[1]), b = linear(rgb[2]);
    const float x = 0.4124f * r + 0.3576f * g + 0.1805f * b;
    const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
    const float z = 0.0193f * r + 0.1192f * g + 0.9505f * b;
    auto f = [](float t) { return t > 0.008856f ? std::cbrt(t) : 7.787f * t + 16.f / 116; };
    const float fx = f(x / 0.95047f), fy = f(y), fz = f(z / 1.08883f);
    return {116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz)};
}

struct Patch {
    int x, y;
    float s[3], v[3];
    int pixels;
    bool moved = false;
};

// Flat patches inside both photos, away from clipping and black
std::vector<Patch> patches(const Rgb& s, const Rgb& v, const Pose& p, int& total) {
    std::vector<Patch> out;
    total = 0;
    for (int by = 0; by + BLOCK <= s.h; by += BLOCK) {
        for (int bx = 0; bx + BLOCK <= s.w; bx += BLOCK) {
            total++;
            Patch q{bx, by, {0, 0, 0}, {0, 0, 0}, 0};
            double ys = 0, yss = 0, yv = 0, yvv = 0;
            bool ok = true;
            for (int y = by; y < by + BLOCK && ok; y++) {
                for (int x = bx; x < bx + BLOCK; x++) {
                    double u, w;
                    p.map((x + 0.5) / s.w, (y + 0.5) / s.w, u, w);
                    float b[3];
                    if (!sample(v, float(u * v.w - 0.5), float(w * v.w - 0.5), b)) {
                        ok = false;
                        break;
                    }
                    const uint8_t* a = s.at(x, y);
                    for (int k = 0; k < 3; k++) {
                        if (a[k] >= CLIPPED || b[k] >= CLIPPED) ok = false;
                        q.s[k] += a[k];
                        q.v[k] += b[k];
                    }
                    const double la = luma(a), lb = luma(b);
                    ys += la;
                    yss += la * la;
                    yv += lb;
                    yvv += lb * lb;
                    q.pixels++;
                }
            }
            if (!ok) continue;
            const double n = q.pixels;
            const double spreadS = std::sqrt(std::max(0.0, yss / n - (ys / n) * (ys / n)));
            const double spreadV = std::sqrt(std::max(0.0, yvv / n - (yv / n) * (yv / n)));
            if (spreadS > FLAT_SPREAD || spreadV > FLAT_SPREAD) continue;
            if (ys / n < DARKEST || yv / n < DARKEST) continue;
            for (int k = 0; k < 3; k++) {
                q.s[k] /= float(n);
                q.v[k] /= float(n);
            }
            out.push_back(q);
        }
    }
    return out;
}

float median(std::vector<float> a) {
    if (a.empty()) return 0;
    std::nth_element(a.begin(), a.begin() + a.size() / 2, a.end());
    return a[a.size() / 2];
}

float percentile(std::vector<float> a, float q) {
    if (a.empty()) return 0;
    std::sort(a.begin(), a.end());
    return a[std::min(a.size() - 1, size_t(q * (a.size() - 1) + 0.5f))];
}

// Samsung luma for Vcam luma: medians in 16 bins, joined by straight lines
struct Curve {
    std::vector<float> in, out;

    void fit(const std::vector<Patch>& ps) {
        std::vector<float> xs[16], ys[16];
        for (const Patch& p : ps) {
            if (p.moved) continue;
            const float yv = luma(p.v);
            const int bin = std::min(15, int(yv / 16));
            xs[bin].push_back(yv);
            ys[bin].push_back(luma(p.s));
        }
        in.clear();
        out.clear();
        std::vector<float> weight;
        for (int i = 0; i < 16; i++) {
            if (xs[i].size() < 8) continue;
            in.push_back(median(xs[i]));
            out.push_back(median(ys[i]));
            weight.push_back(float(xs[i].size()));
        }
        // Brightness never goes down: neighbours that disagree are pooled
        for (size_t i = 1; i < out.size();) {
            if (out[i] >= out[i - 1]) {
                i++;
                continue;
            }
            const float w = weight[i - 1] + weight[i];
            in[i - 1] = (in[i - 1] * weight[i - 1] + in[i] * weight[i]) / w;
            out[i - 1] = (out[i - 1] * weight[i - 1] + out[i] * weight[i]) / w;
            weight[i - 1] = w;
            in.erase(in.begin() + long(i));
            out.erase(out.begin() + long(i));
            weight.erase(weight.begin() + long(i));
            if (i > 1) i--;
        }
    }

    float at(float x) const {
        if (in.empty()) return x;
        if (x <= in.front()) return in.front() > 0 ? out.front() * x / in.front() : out.front();
        for (size_t i = 1; i < in.size(); i++) {
            if (x <= in[i]) {
                const float t = (x - in[i - 1]) / std::max(1e-3f, in[i] - in[i - 1]);
                return out[i - 1] + t * (out[i] - out[i - 1]);
            }
        }
        const float t = (x - in.back()) / std::max(1e-3f, 255 - in.back());
        return out.back() + t * (255 - out.back());
    }
};

// Patches whose brightness does not follow the others: something moved between the two shots
int dropMoved(std::vector<Patch>& ps, const Curve& c) {
    std::vector<float> r;
    for (const Patch& p : ps) r.push_back(std::fabs(luma(p.s) - c.at(luma(p.v))));
    const float limit = std::max(10.f, 4 * 1.4826f * median(r));
    int dropped = 0;
    for (size_t i = 0; i < ps.size(); i++) {
        if (r[i] > limit) {
            ps[i].moved = true;
            dropped++;
        }
    }
    return dropped;
}

float deltaE(const float* x, const float* y) {
    const Lab a = toLab(x), b = toLab(y);
    return std::sqrt((a.L - b.L) * (a.L - b.L) + (a.a - b.a) * (a.a - b.a) +
                     (a.b - b.b) * (a.b - b.b));
}

bool invert(const double* a, double* r) {
    const double c0 = a[4] * a[8] - a[5] * a[7];
    const double c1 = a[5] * a[6] - a[3] * a[8];
    const double c2 = a[3] * a[7] - a[4] * a[6];
    const double det = a[0] * c0 + a[1] * c1 + a[2] * c2;
    if (std::fabs(det) < 1e-12) return false;
    const double r9[9] = {c0, a[2] * a[7] - a[1] * a[8], a[1] * a[5] - a[2] * a[4],
                          c1, a[0] * a[8] - a[2] * a[6], a[2] * a[3] - a[0] * a[5],
                          c2, a[1] * a[6] - a[0] * a[7], a[0] * a[4] - a[1] * a[3]};
    for (int i = 0; i < 9; i++) r[i] = r9[i] / det;
    return true;
}

// What one global transform leaves: Vcam brightness through the curve, then a 3x3 matrix in
// linear light. What it cannot explain is local or depends on the scene.
struct Model {
    Curve curve;
    double m[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    // Rows that add up to one: greys stay grey and the white balance stays outside the model
    bool keepGrey = false;

    void toned(const float* v, float lin[3]) const {
        const float y = luma(v);
        const float gain = y > 0.5f ? curve.at(y) / y : 1;
        for (int k = 0; k < 3; k++) lin[k] = linear(std::min(255.f, v[k] * gain));
    }

    void apply(const float* v, float out[3]) const {
        float t[3];
        toned(v, t);
        for (int i = 0; i < 3; i++) {
            out[i] = encode(float(m[i * 3] * t[0] + m[i * 3 + 1] * t[1] + m[i * 3 + 2] * t[2]));
        }
    }

    void fitKeepingGrey(const std::vector<Patch>& ps);

    // Least squares: m = (sum s t^T) (sum t t^T)^-1
    void fit(const std::vector<Patch>& ps) {
        curve.fit(ps);
        if (keepGrey) {
            fitKeepingGrey(ps);
            return;
        }
        double a[9] = {0}, b[9] = {0};
        for (const Patch& p : ps) {
            if (p.moved) continue;
            float t[3];
            toned(p.v, t);
            for (int i = 0; i < 3; i++) {
                const double si = linear(p.s[i]);
                for (int j = 0; j < 3; j++) {
                    a[i * 3 + j] += double(t[i]) * t[j];
                    b[i * 3 + j] += si * t[j];
                }
            }
        }
        // A pair holds few colours: the matrix leans towards none
        const double ridge = 0.02 * (a[0] + a[4] + a[8]);
        for (int i = 0; i < 3; i++) {
            a[i * 4] += ridge;
            b[i * 4] += ridge;
        }
        double inv[9];
        if (!invert(a, inv)) return;
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                m[i * 3 + j] = b[i * 3] * inv[j] + b[i * 3 + 1] * inv[3 + j] +
                               b[i * 3 + 2] * inv[6 + j];
            }
        }
    }
};

// Row i is e_i + (ka, kb, -ka - kb): what is left after the tone, regressed on the two colour
// differences
void fitRowsKeepingGrey(Model& model, const std::vector<Patch>& ps) {
    for (int i = 0; i < 3; i++) {
        double a00 = 0, a01 = 0, a11 = 0, b0 = 0, b1 = 0;
        for (const Patch& p : ps) {
            if (p.moved) continue;
            float t[3];
            model.toned(p.v, t);
            const double x0 = t[0] - t[2], x1 = t[1] - t[2], r = linear(p.s[i]) - t[i];
            a00 += x0 * x0;
            a01 += x0 * x1;
            a11 += x1 * x1;
            b0 += x0 * r;
            b1 += x1 * r;
        }
        const double ridge = 0.02 * (a00 + a11) + 1e-9;
        a00 += ridge;
        a11 += ridge;
        const double det = a00 * a11 - a01 * a01;
        const double ka = (b0 * a11 - b1 * a01) / det, kb = (a00 * b1 - a01 * b0) / det;
        model.m[i * 3] = (i == 0) + ka;
        model.m[i * 3 + 1] = (i == 1) + kb;
        model.m[i * 3 + 2] = (i == 2) - ka - kb;
    }
}

void Model::fitKeepingGrey(const std::vector<Patch>& ps) { fitRowsKeepingGrey(*this, ps); }

// Patches the global transform misses by far, though their brightness agreed
int dropMovedColour(std::vector<Patch>& ps, const Model& model) {
    std::vector<float> r(ps.size(), 0.f), live;
    for (size_t i = 0; i < ps.size(); i++) {
        if (ps[i].moved) continue;
        float o[3];
        model.apply(ps[i].v, o);
        r[i] = deltaE(o, ps[i].s);
        live.push_back(r[i]);
    }
    const float limit = std::max(6.f, 3 * 1.4826f * median(live));
    int dropped = 0;
    for (size_t i = 0; i < ps.size(); i++) {
        if (!ps[i].moved && r[i] > limit) {
            ps[i].moved = true;
            dropped++;
        }
    }
    return dropped;
}

const char* HUE_NAMES[8] = {"pink-red", "orange/skin", "yellow", "yellow-green",
                            "green", "cyan", "blue", "purple"};

void report(const std::vector<Patch>& ps, const Model& model) {
    const Curve& c = model.curve;
    printf("tone     vcam Y -> samsung Y:");
    for (size_t i = 0; i < c.in.size(); i++) printf(" %.0f->%.0f", c.in[i], c.out[i]);
    printf("\n");

    // White balance where Samsung's patch is grey
    double sl[3] = {0, 0, 0}, vl[3] = {0, 0, 0}, va = 0, vb = 0, sa = 0, sb = 0;
    int neutral = 0;
    std::vector<float> errors, after;
    std::vector<float> ratio[8], shift[8], lift[8];
    for (const Patch& p : ps) {
        if (p.moved) continue;
        const Lab ls = toLab(p.s), lv = toLab(p.v);
        errors.push_back(deltaE(p.s, p.v));
        float o[3];
        model.apply(p.v, o);
        after.push_back(deltaE(p.s, o));
        if (ls.chroma() < NEUTRAL_CHROMA && ls.L > 25) {
            for (int k = 0; k < 3; k++) {
                sl[k] += linear(p.s[k]);
                vl[k] += linear(p.v[k]);
            }
            va += lv.a;
            vb += lv.b;
            sa += ls.a;
            sb += ls.b;
            neutral++;
        }
        if (ls.chroma() >= COLOURED_CHROMA && lv.chroma() > 1) {
            const int sector = int((ls.hue() + 22.5f) / 45) % 8;
            ratio[sector].push_back(ls.chroma() / lv.chroma());
            float d = ls.hue() - lv.hue();
            if (d > 180) d -= 360;
            if (d < -180) d += 360;
            shift[sector].push_back(d);
            lift[sector].push_back(ls.L - lv.L);
        }
    }
    if (neutral) {
        printf("neutral  %d patches: vcam R/G %.3f B/G %.3f (a %+.1f b %+.1f), "
               "samsung R/G %.3f B/G %.3f (a %+.1f b %+.1f)\n",
               neutral, vl[0] / vl[1], vl[2] / vl[1], va / neutral, vb / neutral, sl[0] / sl[1],
               sl[2] / sl[1], sa / neutral, sb / neutral);
    } else {
        printf("neutral  no grey patches\n");
    }
    printf("colour   Samsung hue: patches, chroma samsung/vcam, hue shift deg, L samsung-vcam\n");
    for (int i = 0; i < 8; i++) {
        if (ratio[i].size() < 3) continue;
        printf("         %-12s %4zu  %.2f  %+5.1f  %+5.1f\n", HUE_NAMES[i], ratio[i].size(),
               median(ratio[i]), median(shift[i]), median(lift[i]));
    }
    if (!errors.empty()) {
        float sum = 0, sumAfter = 0;
        for (size_t i = 0; i < errors.size(); i++) {
            sum += errors[i];
            sumAfter += after[i];
        }
        printf("error    dE76 mean %.1f p90 %.1f; after tone + matrix mean %.1f p90 %.1f\n",
               sum / errors.size(), percentile(errors, 0.9f), sumAfter / after.size(),
               percentile(after, 0.9f));
    }
    const double* m = model.m;
    printf("matrix   linear, after the tone: %.3f %.3f %.3f / %.3f %.3f %.3f / %.3f %.3f %.3f\n",
           m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7], m[8]);
}

void paintBox(Rgb& im, int x0, int y0, int side, uint8_t r, uint8_t g, uint8_t b) {
    for (int i = 0; i < side; i++) {
        const int pts[4][2] = {{x0 + i, y0}, {x0 + i, y0 + side - 1}, {x0, y0 + i},
                               {x0 + side - 1, y0 + i}};
        for (const auto& q : pts) {
            uint8_t* p = im.at(q[0], q[1]);
            p[0] = r;
            p[1] = g;
            p[2] = b;
        }
    }
}

// Vcam to Samsung white balance of one scene, as gains on linear red and blue
struct Gains {
    double r = 1, b = 1;
    int neutral = 0;
};

// Where Samsung's patch is grey, Vcam's colour is the cast to take out
Gains whiteBalance(const std::vector<Patch>& ps) {
    double sl[3] = {0, 0, 0}, vl[3] = {0, 0, 0};
    Gains g;
    for (const Patch& p : ps) {
        const Lab ls = toLab(p.s);
        if (ls.chroma() >= NEUTRAL_CHROMA || ls.L <= 25) continue;
        for (int k = 0; k < 3; k++) {
            sl[k] += linear(p.s[k]);
            vl[k] += linear(p.v[k]);
        }
        g.neutral++;
    }
    if (g.neutral < 10) return g;
    g.r = (sl[0] / sl[1]) / (vl[0] / vl[1]);
    g.b = (sl[2] / sl[1]) / (vl[2] / vl[1]);
    return g;
}

std::vector<Patch> balanced(const std::vector<Patch>& ps, const Gains& g) {
    std::vector<Patch> out = ps;
    for (Patch& p : out) {
        p.v[0] = encode(float(linear(p.v[0]) * g.r));
        p.v[1] = encode(linear(p.v[1]));
        p.v[2] = encode(float(linear(p.v[2]) * g.b));
    }
    return out;
}

float meanError(const std::vector<Patch>& ps, const Model* model) {
    double sum = 0;
    for (const Patch& p : ps) {
        float o[3] = {p.v[0], p.v[1], p.v[2]};
        if (model) model->apply(p.v, o);
        sum += deltaE(o, p.s);
    }
    return ps.empty() ? 0.f : float(sum / ps.size());
}

bool readSamples(const char* path, std::vector<Patch>& out) {
    FILE* f = fopen(path, "r");
    if (!f) return false;
    char header[256];
    if (!fgets(header, sizeof header, f)) {
        fclose(f);
        return false;
    }
    Patch p{0, 0, {0, 0, 0}, {0, 0, 0}, 0};
    while (fscanf(f, "%f,%f,%f,%f,%f,%f,%d", &p.v[0], &p.v[1], &p.v[2], &p.s[0], &p.s[1],
                  &p.s[2], &p.pixels) == 7) {
        out.push_back(p);
    }
    fclose(f);
    return !out.empty();
}

Model sharedModel(const std::vector<std::vector<Patch>>& pairs,
                  const std::vector<Gains>& gains, int leaveOut, bool matrix) {
    std::vector<Patch> all;
    for (size_t i = 0; i < pairs.size(); i++) {
        if (int(i) == leaveOut) continue;
        const std::vector<Patch> b = balanced(pairs[i], gains[i]);
        all.insert(all.end(), b.begin(), b.end());
    }
    Model m;
    m.keepGrey = true;
    m.fit(all);
    if (!matrix) std::fill(m.m, m.m + 9, 0.0), m.m[0] = m.m[4] = m.m[8] = 1;
    return m;
}

// samfit fit A.csv B.csv ...: one camera side, one CSV per scene. White balance is fitted per
// scene, tone and colour are shared; each scene is checked against a model fitted on the others.
// The "left" lines are per Samsung hue what the full model fitted on all scenes still misses.
int fitMain(int count, char** paths) {
    std::vector<std::vector<Patch>> pairs(static_cast<size_t>(count));
    std::vector<Gains> gains(static_cast<size_t>(count));
    for (int i = 0; i < count; i++) {
        if (!readSamples(paths[i], pairs[size_t(i)])) {
            fprintf(stderr, "cannot read %s\n", paths[i]);
            return 1;
        }
        gains[size_t(i)] = whiteBalance(pairs[size_t(i)]);
    }
    // dE of each scene: as it is, with its own white balance, then with tone (and matrix) fitted
    // on the other scenes only, and last with the other scenes' white balance too
    printf("scene                      patches grey  gain R  gain B | dE raw    wb  +tone  "
           "+matrix  all from others\n");
    for (int i = 0; i < count; i++) {
        const size_t k = size_t(i);
        const Model others = sharedModel(pairs, gains, i, true);
        const Model othersTone = sharedModel(pairs, gains, i, false);
        // White balance a fixed table would carry: the mean of the other scenes'
        Gains mean;
        int n = 0;
        double lr = 0, lb = 0;
        for (int j = 0; j < count; j++) {
            if (j == i) continue;
            lr += std::log(gains[size_t(j)].r);
            lb += std::log(gains[size_t(j)].b);
            n++;
        }
        if (n) {
            mean.r = std::exp(lr / n);
            mean.b = std::exp(lb / n);
        }
        const std::vector<Patch> own = balanced(pairs[k], gains[k]);
        printf("%-26s %7zu %4d  %6.3f  %6.3f | %6.1f %5.1f  %5.1f  %7.1f  %14.1f\n", paths[i],
               pairs[k].size(), gains[k].neutral, gains[k].r, gains[k].b,
               meanError(pairs[k], nullptr), meanError(own, nullptr),
               count > 1 ? meanError(own, &othersTone) : 0.f,
               count > 1 ? meanError(own, &others) : 0.f,
               count > 1 ? meanError(balanced(pairs[k], mean), &othersTone) : 0.f);
    }

    const Model model = sharedModel(pairs, gains, -1, true);
    printf("tone     vcam Y -> samsung Y, after white balance:");
    for (size_t i = 0; i < model.curve.in.size(); i++) {
        printf(" %.0f->%.0f", model.curve.in[i], model.curve.out[i]);
    }
    const double* m = model.m;
    printf("\nmatrix   linear, grey kept: %.3f %.3f %.3f / %.3f %.3f %.3f / %.3f %.3f %.3f\n",
           m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7], m[8]);

    // What the model leaves per Samsung hue
    std::vector<float> ratio[8], shift[8], lift[8];
    for (size_t i = 0; i < pairs.size(); i++) {
        for (const Patch& p : balanced(pairs[i], gains[i])) {
            float o[3];
            model.apply(p.v, o);
            const Lab ls = toLab(p.s), lo = toLab(o);
            if (ls.chroma() < COLOURED_CHROMA || lo.chroma() <= 1) continue;
            const int sector = int((ls.hue() + 22.5f) / 45) % 8;
            ratio[sector].push_back(ls.chroma() / lo.chroma());
            float d = ls.hue() - lo.hue();
            if (d > 180) d -= 360;
            if (d < -180) d += 360;
            shift[sector].push_back(d);
            lift[sector].push_back(ls.L - lo.L);
        }
    }
    printf("left     Samsung hue: patches, chroma samsung/model, hue shift deg, L samsung-model\n");
    for (int i = 0; i < 8; i++) {
        if (ratio[i].size() < 5) continue;
        printf("         %-12s %4zu  %.2f  %+5.1f  %+5.1f\n", HUE_NAMES[i], ratio[i].size(),
               median(ratio[i]), median(shift[i]), median(lift[i]));
    }
    return 0;
}

// Faz 12.5: compares flat-patch high-pass noise and edge sharpness on the aligned overlap
void reportTexture(const Rgb& s, const Rgb& warped, const std::vector<uint8_t>& inside,
                   const std::vector<Patch>& ps) {
    auto lumaAt = [](const Rgb& im, int x, int y) { return luma(im.at(x, y)); };
    double ns2 = 0, nv2 = 0;
    size_t nFlat = 0;
    for (const Patch& p : ps) {
        if (p.moved) continue;
        for (int y = std::max(1, p.y + 1); y < std::min(s.h - 1, p.y + BLOCK - 1); y++) {
            for (int x = std::max(1, p.x + 1); x < std::min(s.w - 1, p.x + BLOCK - 1); x++) {
                if (!inside[size_t(y) * s.w + x]) continue;
                float ms = 0, mv = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        ms += lumaAt(s, x + dx, y + dy);
                        mv += lumaAt(warped, x + dx, y + dy);
                    }
                }
                const float ds = lumaAt(s, x, y) - ms / 9.f;
                const float dv = lumaAt(warped, x, y) - mv / 9.f;
                ns2 += ds * ds;
                nv2 += dv * dv;
                nFlat++;
            }
        }
    }
    std::vector<float> es, ev;
    for (int y = 2; y < s.h - 2; y += 2) {
        for (int x = 2; x < s.w - 2; x += 2) {
            if (!inside[size_t(y) * s.w + x]) continue;
            const float gsx = lumaAt(s, x + 1, y) - lumaAt(s, x - 1, y);
            const float gsy = lumaAt(s, x, y + 1) - lumaAt(s, x, y - 1);
            const float gs = std::sqrt(gsx * gsx + gsy * gsy);
            if (gs < 18.f) continue;
            const float gvx = lumaAt(warped, x + 1, y) - lumaAt(warped, x - 1, y);
            const float gvy = lumaAt(warped, x, y + 1) - lumaAt(warped, x, y - 1);
            es.push_back(gs);
            ev.push_back(std::sqrt(gvx * gvx + gvy * gvy));
        }
    }
    const double noiseS = nFlat > 0 ? std::sqrt(ns2 / nFlat) : 0.0;
    const double noiseV = nFlat > 0 ? std::sqrt(nv2 / nFlat) : 0.0;
    const float edgeS = es.empty() ? 0.f : median(es);
    const float edgeV = ev.empty() ? 0.f : median(ev);
    printf("texture  noise vcam %.2f samsung %.2f (%.2fx)  edge vcam %.1f samsung %.1f (%.2fx)\n",
           noiseV, noiseS, noiseV > 1e-4 ? noiseS / noiseV : 0.0,
           edgeV, edgeS, edgeV > 1e-4 ? edgeS / edgeV : 0.0);
}

}  // namespace

int main(int argc, char** argv) {
    if (argc > 1 && !strcmp(argv[1], "fit")) return fitMain(argc - 2, argv + 2);
    const char* paths[2] = {nullptr, nullptr};
    const char* viewPath = nullptr;
    const char* samplesPath = nullptr;
    int positional = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--view") && i + 1 < argc) {
            viewPath = argv[++i];
        } else if (!strcmp(argv[i], "--samples") && i + 1 < argc) {
            samplesPath = argv[++i];
        } else if (positional < 2) {
            paths[positional++] = argv[i];
        }
    }
    if (positional < 2) {
        fprintf(stderr, "usage: samfit SAMSUNG.jpg VCAM.jpg [--view out.jpg] [--samples out.csv]\n");
        return 2;
    }

    Rgb raw[2], img[2];
    ExifMeta meta[2];
    for (int i = 0; i < 2; i++) {
        int fw, fh;
        if (!readJpeg(paths[i], raw[i], meta[i], fw, fh)) {
            fprintf(stderr, "cannot read %s\n", paths[i]);
            return 1;
        }
        img[i] = upright(raw[i], meta[i].orientation);
        printf("%-8s %dx%d orientation %d -> %dx%d", i ? "vcam" : "samsung", fw, fh,
               meta[i].orientation, img[i].w, img[i].h);
        if (meta[i].iso > 0) printf("  ISO %d", meta[i].iso);
        if (meta[i].exposureSec > 0) {
            if (meta[i].exposureSec < 0.5)
                printf("  1/%.0fs", 1.0 / meta[i].exposureSec);
            else
                printf("  %.2fs", meta[i].exposureSec);
        }
        if (!meta[i].software.empty()) printf("  [%s]", meta[i].software.c_str());
        printf("\n");
    }
    const Rgb& s = img[0];
    const Rgb& v = img[1];
    if ((s.w > s.h) != (v.w > v.h)) printf("warning  one photo is portrait, the other landscape\n");

    const Pose pose = align(s, v);
    printf("pose     scale %.3f turn %+.2f deg centre %.3f %.3f mirror %s match %.2f\n",
           pose.scale, pose.angle / DEGREE, pose.cx, pose.cy, pose.mirror ? "yes" : "no",
           pose.match);
    if (pose.match < 0.5) printf("warning  weak match: check the alignment with --view\n");

    int total = 0;
    std::vector<Patch> ps = patches(s, v, pose, total);
    Model model;
    model.curve.fit(ps);
    int moved = dropMoved(ps, model.curve);
    model.fit(ps);
    moved += dropMovedColour(ps, model);
    model.fit(ps);
    printf("patches  %d, flat in both %zu, moved %d\n", total, ps.size(), moved);

    // Overall brightness where the two photos overlap
    Rgb warped = s;
    std::vector<float> ls, lv;
    std::vector<uint8_t> inside(size_t(s.w) * s.h, 0);
    for (int y = 0; y < s.h; y++) {
        for (int x = 0; x < s.w; x++) {
            double u, w;
            pose.map((x + 0.5) / s.w, (y + 0.5) / s.w, u, w);
            float b[3] = {0, 0, 0};
            if (sample(v, float(u * v.w - 0.5), float(w * v.w - 0.5), b)) {
                inside[size_t(y) * s.w + x] = 1;
                if ((x | y) % 4 == 0) {
                    ls.push_back(luma(s.at(x, y)));
                    lv.push_back(luma(b));
                }
            }
            uint8_t* o = warped.at(x, y);
            for (int k = 0; k < 3; k++) o[k] = uint8_t(std::lround(b[k]));
        }
    }
    printf("luma     p1/p50/p99 vcam %.0f/%.0f/%.0f samsung %.0f/%.0f/%.0f\n",
           percentile(lv, 0.01f), percentile(lv, 0.5f), percentile(lv, 0.99f),
           percentile(ls, 0.01f), percentile(ls, 0.5f), percentile(ls, 0.99f));
    report(ps, model);
    reportTexture(s, warped, inside, ps);

    if (samplesPath) {
        FILE* f = fopen(samplesPath, "w");
        if (!f) {
            fprintf(stderr, "cannot write %s\n", samplesPath);
            return 1;
        }
        fprintf(f, "vcam_r,vcam_g,vcam_b,samsung_r,samsung_g,samsung_b,pixels\n");
        for (const Patch& p : ps) {
            if (p.moved) continue;
            fprintf(f, "%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%d\n", p.v[0], p.v[1], p.v[2], p.s[0],
                    p.s[1], p.s[2], p.pixels);
        }
        fclose(f);
    }

    if (viewPath) {
        Rgb view;
        view.w = s.w * 3;
        view.h = s.h;
        view.px.assign(size_t(view.w) * view.h * 3, 0);
        Rgb marked = s;
        for (const Patch& p : ps) {
            if (p.moved) paintBox(marked, p.x, p.y, BLOCK, 255, 0, 0);
            else paintBox(marked, p.x, p.y, BLOCK, 0, 255, 0);
        }
        const int tile = std::max(16, s.w / 12);
        for (int y = 0; y < s.h; y++) {
            for (int x = 0; x < s.w; x++) {
                const bool in = inside[size_t(y) * s.w + x];
                memcpy(view.at(x, y), marked.at(x, y), 3);
                if (in) memcpy(view.at(s.w + x, y), warped.at(x, y), 3);
                const bool fromVcam = in && ((x / tile + y / tile) & 1);
                memcpy(view.at(2 * s.w + x, y), fromVcam ? warped.at(x, y) : s.at(x, y), 3);
            }
        }
        if (!writeJpeg(viewPath, view)) {
            fprintf(stderr, "cannot write %s\n", viewPath);
            return 1;
        }
    }
    return 0;
}
