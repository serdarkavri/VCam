package com.vcam.photon;

import android.os.SystemClock;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Locale;
import java.util.stream.IntStream;

/**
 * Sam Engine (ROADMAP Faz 12.3/12.4/12.5): stock-camera-inspired tone and crisp micro-texture,
 * one curve per camera side. Only photos are compared, no Samsung code.
 * <p>
 * A pixel's luma (BT.601 weights on 8-bit sRGB) goes through a monotone cubic curve and all three
 * channels are scaled by the same gain so hue stays intact. Highlights that would push a channel
 * past 255 pull smoothly towards the pixel's target luma instead of clipping independently. After
 * tone mapping, a fast luminance-only noise-gated unsharp mask restores fine texture (hair,
 * stubble, fabric) without amplifying flat-area noise or adding colour halos.
 */
public final class SamTone {
    private static final String TAG = "SamTone";

    /** Bumped whenever a curve or its application changes; the photo's EXIF Software tag carries it. */
    public static final int VERSION = 5;

    // Front curve v5: deeper, dimensional indoor lighting (rich blacks, natural facial shadow
    // modeling, controlled highlights without washing out forehead/cheeks). All shadow/midtone
    // slopes stay <= 1.05 so low-light merge noise is never amplified.
    private static final float[][] FRONT_POINTS = {
            {15, 7}, {25, 13}, {40, 26}, {64, 48}, {96, 80}, {128, 111},
            {160, 143}, {192, 176}, {224, 211},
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
    private static final int GAIN_ONE = 1 << GAIN_BITS;
    private static final int GAIN_HALF = 1 << (GAIN_BITS - 1);

    // ISO-adaptive attenuation (Faz 12.4): full curve up to ISO_FULL, tapering gently down to
    // MIN_STRENGTH at ISO_MIN so dim rooms still keep their dimensional tone without crushing.
    private static final int ISO_FULL = 800;
    private static final int ISO_MIN = 3200;
    private static final float MIN_STRENGTH = 0.60f;
    private static final double LOG_ISO_FULL = Math.log(ISO_FULL);
    private static final double LOG_ISO_SPAN = Math.log(ISO_MIN) - LOG_ISO_FULL;

    // Luminance-only noise-gated micro-detail sharpening (Faz 12.5)
    private static final float FRONT_SHARP_AMOUNT = 0.45f;
    private static final float BACK_SHARP_AMOUNT = 0.30f;
    private static final int MAX_SHARP_DELTA = 16;

    private static SamTone front;
    private static SamTone back;

    private final String side;
    private final boolean frontFacing;
    private final int[] gain = new int[STEPS + 1];

    private SamTone(String side, boolean frontFacing, float[][] points) {
        this.side = side;
        this.frontFacing = frontFacing;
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
        gain[0] = GAIN_ONE;
        int segment = 0;
        for (int i = 1; i <= STEPS; i++) {
            float x = i / 4f;
            while (segment < xs.length - 2 && x > xs[segment + 1]) segment++;
            float y = hermite(xs, ys, slopes, segment, x);
            gain[i] = Math.round(y / x * GAIN_ONE);
        }
    }

    /** The curve of one camera side. */
    static synchronized SamTone forSide(boolean frontFacing) {
        if (frontFacing) {
            if (front == null) front = new SamTone("front", true, FRONT_POINTS);
            return front;
        }
        if (back == null) back = new SamTone("back", false, BACK_POINTS);
        return back;
    }

    /** Curve strength in [MIN_STRENGTH, 1] for the shot's ISO (1 when ISO is unknown or <= ISO_FULL). */
    static float strengthForIso(int iso) {
        if (iso <= ISO_FULL) return 1f;
        if (iso >= ISO_MIN) return MIN_STRENGTH;
        float t = (float) ((Math.log(iso) - LOG_ISO_FULL) / LOG_ISO_SPAN);
        return 1f - t * (1f - MIN_STRENGTH);
    }

    /**
     * Applies the tone curve and luminance-only micro-detail sharpening in place to RGBA_8888
     * pixels, row by row without padding.
     *
     * @param iso shot ISO for low-light attenuation and noise gate, or 0 if unknown
     * @return concise report for EXIF ImageDescription
     */
    String apply(ByteBuffer pixels, int width, int height, int iso) {
        long start = SystemClock.elapsedRealtime();
        IntBuffer photo = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        if (photo.capacity() < width * height) {
            throw new IllegalArgumentException("Rendered photo smaller than " + width + "x" + height);
        }
        float strength = strengthForIso(iso);
        int[] activeGain = tableForStrength(strength);
        byte[] yPlane = new byte[width * height];
        int bands = Math.max(1, Runtime.getRuntime().availableProcessors());

        // Pass 1: tone curve + highlight roll-off, saving post-tone luma for micro-detail pass
        IntStream.range(0, bands).parallel().forEach(band -> {
            IntBuffer rows = photo.duplicate();
            int[] line = new int[width];
            for (int y = band * height / bands, end = (band + 1) * height / bands; y < end; y++) {
                rows.position(y * width);
                rows.get(line);
                int rowOffset = y * width;
                for (int x = 0; x < width; x++) {
                    // RGBA bytes read little-endian are 0xAABBGGRR
                    int p = line[x];
                    int r = p & 255;
                    int g = p >>> 8 & 255;
                    int b = p >>> 16 & 255;
                    // 0.299, 0.587, 0.114 in 14 bits, then luma times 4
                    int luma4 = (r * 4899 + g * 9617 + b * 1868 + 2048) >> 12;
                    int k = activeGain[luma4];
                    int rOut = (r * k + GAIN_HALF) >> GAIN_BITS;
                    int gOut = (g * k + GAIN_HALF) >> GAIN_BITS;
                    int bOut = (b * k + GAIN_HALF) >> GAIN_BITS;
                    int yOut = Math.min(255, (luma4 * k + (1 << (GAIN_BITS + 1))) >> (GAIN_BITS + 2));
                    int highest = Math.max(rOut, Math.max(gOut, bOut));
                    if (highest > 255) {
                        // Pull towards the pixel's target luma so hue stays intact instead of clipping
                        if (yOut >= 255) {
                            rOut = 255;
                            gOut = 255;
                            bOut = 255;
                        } else {
                            float keep = (float) (255 - yOut) / (highest - yOut);
                            rOut = clamp8(yOut + Math.round(keep * (rOut - yOut)));
                            gOut = clamp8(yOut + Math.round(keep * (gOut - yOut)));
                            bOut = clamp8(yOut + Math.round(keep * (bOut - yOut)));
                        }
                    }
                    yPlane[rowOffset + x] = (byte) yOut;
                    line[x] = p & 0xFF000000
                            | bOut << 16
                            | gOut << 8
                            | rOut;
                }
                rows.position(y * width);
                rows.put(line);
            }
        });

        // Pass 2: luminance-only noise-gated micro-detail sharpening (preserves flat areas)
        float sharpAmount = frontFacing ? FRONT_SHARP_AMOUNT : BACK_SHARP_AMOUNT;
        int noiseGate = 3 + (iso > 800 ? 1 : 0) + (iso > 1600 ? 1 : 0);
        if (width > 2 && height > 2) {
            IntStream.range(0, bands).parallel().forEach(band -> {
                IntBuffer rows = photo.duplicate();
                int[] line = new int[width];
                int yStart = Math.max(1, band * height / bands);
                int yEnd = Math.min(height - 1, (band + 1) * height / bands);
                for (int y = yStart; y < yEnd; y++) {
                    rows.position(y * width);
                    rows.get(line);
                    int prev = (y - 1) * width;
                    int curr = y * width;
                    int next = (y + 1) * width;
                    for (int x = 1; x < width - 1; x++) {
                        int c = yPlane[curr + x] & 0xFF;
                        int blur = (4 * c
                                + 2 * ((yPlane[curr + x - 1] & 0xFF) + (yPlane[curr + x + 1] & 0xFF)
                                + (yPlane[prev + x] & 0xFF) + (yPlane[next + x] & 0xFF))
                                + (yPlane[prev + x - 1] & 0xFF) + (yPlane[prev + x + 1] & 0xFF)
                                + (yPlane[next + x - 1] & 0xFF) + (yPlane[next + x + 1] & 0xFF)
                                + 8) >> 4;
                        int diff = c - blur;
                        int absDiff = Math.abs(diff);
                        if (absDiff <= noiseGate) continue;
                        int effective = diff > 0 ? diff - noiseGate : diff + noiseGate;
                        int delta = Math.round(effective * sharpAmount);
                        if (delta == 0) continue;
                        if (delta > MAX_SHARP_DELTA) delta = MAX_SHARP_DELTA;
                        else if (delta < -MAX_SHARP_DELTA) delta = -MAX_SHARP_DELTA;

                        int p = line[x];
                        int r = clamp8((p & 255) + delta);
                        int g = clamp8((p >>> 8 & 255) + delta);
                        int b = clamp8((p >>> 16 & 255) + delta);
                        line[x] = p & 0xFF000000 | b << 16 | g << 8 | r;
                    }
                    rows.position(y * width);
                    rows.put(line);
                }
            });
        }

        String report = String.format(Locale.US, "%s v%d, iso %d, strength %.2f, gate %d, %d ms",
                side, VERSION, iso, strength, noiseGate, SystemClock.elapsedRealtime() - start);
        Log.i(TAG, report);
        return report;
    }

    private int[] tableForStrength(float strength) {
        if (strength >= 0.999f) return gain;
        int[] scaled = new int[STEPS + 1];
        scaled[0] = GAIN_ONE;
        for (int i = 1; i <= STEPS; i++) {
            scaled[i] = GAIN_ONE + Math.round(strength * (gain[i] - GAIN_ONE));
        }
        return scaled;
    }

    /**
     * The points' outputs, their offsets from the diagonal smoothed 1-2-1 with the end points
     * kept. Medians of neighbouring luma bins wobble by a few levels, and a steep piece of the
     * curve grows the low light noise the merge leaves.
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

    private static int clamp8(int value) {
        return Math.max(0, Math.min(255, value));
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
