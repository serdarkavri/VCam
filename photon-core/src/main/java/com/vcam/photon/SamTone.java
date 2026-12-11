package com.vcam.photon;

import android.os.SystemClock;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.stream.IntStream;

/**
 * Sam Engine (ROADMAP Faz 12.3): the tone of the stock Samsung camera, one curve per camera side.
 * The curves come from tools/samfit, which compares photos of the same scene taken with the
 * Samsung camera and with Vcam (docs/sam-engine.md). Only photos are compared, no Samsung code.
 * <p>
 * Like samfit's model, a pixel's luma (BT.601 weights on the 8-bit sRGB values) goes through the
 * curve and all three channels are scaled by the same gain, so brightness changes and hue stays.
 * The measured points are smoothed first (see {@link #smoothed}), then joined by a monotone cubic
 * from black to white, so the curve has no corners that could show as bands in smooth gradients.
 */
public final class SamTone {
    private static final String TAG = "SamTone";

    /** Bumped whenever a curve changes; the photo's EXIF Software tag carries it. */
    public static final int VERSION = 2;

    // Vcam luma to Samsung luma, after white balance (samfit fit, 2026-12-11). Front: 3 warm lamp
    // scenes and 1 dim room at ISO ~900; a dim room whose Samsung photo is darker at every tone
    // is left out, that is exposure, not tone. Back: 2 warm lamp scenes.
    private static final float[][] FRONT_POINTS = {
            {15, 10}, {23, 15}, {37, 30}, {53, 52}, {70, 74}, {88, 94}, {109, 113}, {122, 133},
            {139, 147}, {152, 164}, {166, 183}, {180, 194},
    };
    private static final float[][] BACK_POINTS = {
            {15, 12}, {27, 19}, {37, 29}, {53, 56}, {69, 75}, {88, 95}, {102, 114},
            {118, 131}, {139, 155}, {151, 167}, {171, 192}, {184, 207}, {197, 213},
            {213, 229},
    };

    // Luma in quarter steps: the table index of a pixel
    private static final int STEPS = 255 * 4;
    // Gains in 12-bit fixed point
    private static final int GAIN_BITS = 12;

    private static SamTone front;
    private static SamTone back;

    private final String side;
    private final int[] gain = new int[STEPS + 1];

    private SamTone(String side, float[][] points) {
        this.side = side;
        float[] outputs = smoothed(points);
        float[] xs = new float[points.length + 2];
        float[] ys = new float[points.length + 2];
        for (int i = 0; i < points.length; i++) {
            xs[i + 1] = points[i][0];
            ys[i + 1] = outputs[i];
        }
        xs[xs.length - 1] = 255;
        ys[ys.length - 1] = 255;
        float[] slopes = slopes(xs, ys);
        // Black stays black whatever the gain
        gain[0] = 1 << GAIN_BITS;
        int segment = 0;
        for (int i = 1; i <= STEPS; i++) {
            float x = i / 4f;
            while (segment < xs.length - 2 && x > xs[segment + 1]) segment++;
            float y = hermite(xs, ys, slopes, segment, x);
            gain[i] = Math.round(y / x * (1 << GAIN_BITS));
        }
    }

    /** The curve of one camera side. */
    static synchronized SamTone forSide(boolean frontFacing) {
        if (frontFacing) {
            if (front == null) front = new SamTone("front", FRONT_POINTS);
            return front;
        }
        if (back == null) back = new SamTone("back", BACK_POINTS);
        return back;
    }

    /** Applies the curve in place to RGBA_8888 pixels, row by row without padding. */
    void apply(ByteBuffer pixels, int width, int height) {
        long start = SystemClock.elapsedRealtime();
        IntBuffer photo = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        if (photo.capacity() < width * height) {
            throw new IllegalArgumentException("Rendered photo smaller than " + width + "x" + height);
        }
        int bands = Math.max(1, Runtime.getRuntime().availableProcessors());
        IntStream.range(0, bands).parallel().forEach(band -> {
            IntBuffer rows = photo.duplicate();
            int[] line = new int[width];
            for (int y = band * height / bands, end = (band + 1) * height / bands; y < end; y++) {
                rows.position(y * width);
                rows.get(line);
                for (int x = 0; x < width; x++) {
                    // RGBA bytes read little-endian are 0xAABBGGRR
                    int p = line[x];
                    int r = p & 255;
                    int g = p >>> 8 & 255;
                    int b = p >>> 16 & 255;
                    // 0.299, 0.587, 0.114 in 14 bits, then luma times 4
                    int k = gain[(r * 4899 + g * 9617 + b * 1868 + 2048) >> 12];
                    line[x] = p & 0xFF000000
                            | scaled(b, k) << 16
                            | scaled(g, k) << 8
                            | scaled(r, k);
                }
                rows.position(y * width);
                rows.put(line);
            }
        });
        Log.i(TAG, side + " curve v" + VERSION + ", "
                + (SystemClock.elapsedRealtime() - start) + " ms");
    }

    /**
     * The points' outputs, their offsets from the diagonal smoothed 1-2-1 with the end points
     * kept. Medians of neighbouring luma bins wobble by a few levels, and a steep piece of the
     * curve grows the low light noise the merge leaves: the first front curve rose with slope 2.5
     * between 54 and 70 and blotched skin at ISO 900. Smoothing brings the steepest slope down to
     * about 1.3 (front) and 1.4 (back) for a mean colour error at most 0.2 higher on the pairs.
     */
    private static float[] smoothed(float[][] points) {
        int n = points.length;
        float[] offset = new float[n];
        for (int i = 0; i < n; i++) offset[i] = points[i][1] - points[i][0];
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            float o = i == 0 || i == n - 1
                    ? offset[i]
                    : (offset[i - 1] + 2 * offset[i] + offset[i + 1]) / 4;
            out[i] = points[i][0] + o;
        }
        return out;
    }

    private static int scaled(int channel, int gain) {
        return Math.min(255, (channel * gain + (1 << (GAIN_BITS - 1))) >> GAIN_BITS);
    }

    // Slopes at the points that keep each piece monotone (Fritsch and Carlson, with the weighted
    // harmonic mean inside and the shape preserving three-point formula at the two ends)
    private static float[] slopes(float[] xs, float[] ys) {
        int n = xs.length;
        float[] h = new float[n - 1];
        float[] delta = new float[n - 1];
        for (int i = 0; i < n - 1; i++) {
            h[i] = xs[i + 1] - xs[i];
            delta[i] = (ys[i + 1] - ys[i]) / h[i];
        }
        float[] d = new float[n];
        for (int i = 1; i < n - 1; i++) {
            if (delta[i - 1] * delta[i] <= 0) continue;
            float w1 = 2 * h[i] + h[i - 1];
            float w2 = h[i] + 2 * h[i - 1];
            d[i] = (w1 + w2) / (w1 / delta[i - 1] + w2 / delta[i]);
        }
        d[0] = endSlope(h[0], h[1], delta[0], delta[1]);
        d[n - 1] = endSlope(h[n - 2], h[n - 3], delta[n - 2], delta[n - 3]);
        return d;
    }

    private static float endSlope(float h0, float h1, float delta0, float delta1) {
        float d = ((2 * h0 + h1) * delta0 - h0 * delta1) / (h0 + h1);
        if (Math.signum(d) != Math.signum(delta0)) return 0;
        if (Math.signum(delta0) != Math.signum(delta1) && Math.abs(d) > 3 * Math.abs(delta0)) {
            return 3 * delta0;
        }
        return d;
    }

    private static float hermite(float[] xs, float[] ys, float[] d, int k, float x) {
        float h = xs[k + 1] - xs[k];
        float t = (x - xs[k]) / h;
        float t2 = t * t;
        float t3 = t2 * t;
        return (2 * t3 - 3 * t2 + 1) * ys[k]
                + (t3 - 2 * t2 + t) * h * d[k]
                + (-2 * t3 + 3 * t2) * ys[k + 1]
                + (t3 - t2) * h * d[k + 1];
    }
}
