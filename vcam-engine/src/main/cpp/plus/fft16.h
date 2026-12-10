// 16x16 complex FFT over four lanes at once, one lane per Bayer position. Compiles to NEON (or
// SSE) through the vector extensions, without intrinsics.
#pragma once

namespace vcamplus {

typedef float f4 __attribute__((vector_size(16)));

struct c4 {
    f4 re;
    f4 im;
};

constexpr int kTile = 16;

inline void fft16(c4 *x, int stride) {
    // cos and sin of 2*pi*k/16
    static constexpr float kCos[8] = {1.0f, 0.92387953f, 0.70710678f, 0.38268343f,
                                      0.0f, -0.38268343f, -0.70710678f, -0.92387953f};
    static constexpr float kSin[8] = {0.0f, 0.38268343f, 0.70710678f, 0.92387953f,
                                      1.0f, 0.92387953f, 0.70710678f, 0.38268343f};
    static constexpr int kReverse[16] = {0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15};
    c4 t[16];
    for (int i = 0; i < 16; i++) t[i] = x[kReverse[i] * stride];
    for (int len = 2; len <= 16; len <<= 1) {
        const int half = len / 2;
        const int step = 16 / len;
        for (int i = 0; i < 16; i += len) {
            for (int k = 0; k < half; k++) {
                const float wr = kCos[k * step];
                const float wi = -kSin[k * step];
                const c4 a = t[i + k];
                const c4 b = t[i + k + half];
                const f4 br = b.re * wr - b.im * wi;
                const f4 bi = b.re * wi + b.im * wr;
                t[i + k] = {a.re + br, a.im + bi};
                t[i + k + half] = {a.re - br, a.im - bi};
            }
        }
    }
    for (int i = 0; i < 16; i++) x[i * stride] = t[i];
}

inline void forward(c4 *tile) {
    for (int y = 0; y < kTile; y++) fft16(tile + y * kTile, 1);
    for (int x = 0; x < kTile; x++) fft16(tile + x, kTile);
}

// Inverse through the forward transform of the conjugate; the real part is the result
inline void inverse(c4 *tile) {
    for (int i = 0; i < kTile * kTile; i++) tile[i].im = -tile[i].im;
    forward(tile);
    const float scale = 1.0f / (kTile * kTile);
    for (int i = 0; i < kTile * kTile; i++) tile[i].re *= scale;
}

}  // namespace vcamplus
