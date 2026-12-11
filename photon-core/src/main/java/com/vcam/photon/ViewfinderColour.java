package com.vcam.photon;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.stream.IntStream;

/**
 * Gives a rendered VcamPlus photo the colour of the viewfinder at the shutter press: the camera's
 * own white balance and saturation, which the shot was framed with. Brightness and tone stay the
 * engine's. Both images are averaged into cells first, so the viewfinder's noise and a small shift
 * between the two drop out. The cells are compared as a whole, so the two images need not share
 * orientation or mirroring.
 */
final class ViewfinderColour {
    private static final String TAG = "ViewfinderColour";

    // Cells along the longer side of each image
    private static final int CELLS = 64;
    // Samples along a cell's side at most: plenty for a mean, and quick on a 12 MP photo
    private static final int SAMPLES = 8;
    // A cell counts when its linear luminance is at least this (sRGB about 28), and when no more
    // than this share of its samples has a channel at CLIPPED_LEVEL or above
    private static final float DARKEST = 0.012f;
    private static final int CLIPPED_LEVEL = 250;
    private static final float MOST_CLIPPED = 0.02f;
    // Fewer usable cells than this share of either image: the photo keeps its own colour
    private static final float FEWEST_CELLS = 0.15f;
    // The furthest the white balance may move, as the natural log of a gain (about 0.67x to
    // 1.5x), and the range of the saturation scale
    private static final double MOST_LOG_GAIN = 0.4;
    private static final double LEAST_SATURATION = 0.8;
    private static final double MOST_SATURATION = 1.25;
    // Smaller changes than these are left out
    private static final double LEAST_LOG_GAIN = 0.005;
    private static final double LEAST_SATURATION_CHANGE = 0.01;

    // Rec. 709 luminance weights, the primaries of sRGB
    private static final float[] LUMA = {0.2126f, 0.7152f, 0.0722f};

    private static final float[] TO_LINEAR = new float[256];
    // Linear steps of the encoding table: under a fifth of an 8-bit step even next to black
    private static final int ENCODE_STEPS = 1 << 14;
    private static final byte[] TO_SRGB = new byte[ENCODE_STEPS + 1];

    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            TO_LINEAR[i] = (float) (c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4));
        }
        for (int i = 0; i <= ENCODE_STEPS; i++) {
            double l = (double) i / ENCODE_STEPS;
            double c = l <= 0.0031308 ? l * 12.92 : 1.055 * Math.pow(l, 1 / 2.4) - 0.055;
            TO_SRGB[i] = (byte) Math.round(c * 255);
        }
    }

    private ViewfinderColour() {
    }

    /** One pixel as 0xRRGGBB; higher bits are ignored. */
    private interface Source {
        int rgb(int x, int y);
    }

    /** Linear RGB means of an image's usable cells, three floats each. */
    private static final class Cells {
        final float[] rgb;
        final int count;
        final int total;

        Cells(float[] rgb, int count, int total) {
            this.rgb = rgb;
            this.count = count;
            this.total = total;
        }

        boolean enough() {
            return count >= FEWEST_CELLS * total;
        }
    }

    /**
     * Recolours [pixels], the photo's RGBA_8888 rows, in place.
     *
     * @param viewfinder the viewfinder as it was shown, in any orientation
     */
    static void match(ByteBuffer pixels, int width, int height, Bitmap viewfinder) {
        long start = SystemClock.elapsedRealtime();
        IntBuffer photo = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        if (photo.capacity() < width * height) {
            throw new IllegalArgumentException("Rendered photo smaller than " + width + "x" + height);
        }
        Bitmap shown = viewfinder.getConfig() == Bitmap.Config.HARDWARE
                ? viewfinder.copy(Bitmap.Config.ARGB_8888, false)
                : viewfinder;
        int shownWidth = shown.getWidth();
        int shownHeight = shown.getHeight();
        int[] seenPixels = new int[shownWidth * shownHeight];
        shown.getPixels(seenPixels, 0, shownWidth, 0, 0, shownWidth, shownHeight);

        // RGBA bytes read little-endian are 0xAABBGGRR
        Cells shot = cells(width, height, (x, y) -> {
            int p = photo.get(y * width + x);
            return (p & 255) << 16 | (p >>> 8 & 255) << 8 | (p >>> 16 & 255);
        });
        Cells seen = cells(shownWidth, shownHeight, (x, y) -> seenPixels[y * shownWidth + x]);
        if (!shot.enough() || !seen.enough()) {
            Log.i(TAG, "kept own colour: usable cells photo " + shot.count + "/" + shot.total
                    + ", viewfinder " + seen.count + "/" + seen.total);
            return;
        }

        double[] own = chroma(shot, 1, 1);
        double[] target = chroma(seen, 1, 1);
        double logRed = clamp(target[0] - own[0], -MOST_LOG_GAIN, MOST_LOG_GAIN);
        double logBlue = clamp(target[1] - own[1], -MOST_LOG_GAIN, MOST_LOG_GAIN);
        double gainRed = Math.exp(logRed);
        double gainBlue = Math.exp(logBlue);
        double[] balanced = chroma(shot, gainRed, gainBlue);
        double saturation = balanced[2] > 0
                ? clamp(target[2] / balanced[2], LEAST_SATURATION, MOST_SATURATION)
                : 1;
        String report = "photo " + shot.count + "/" + shot.total + " cells, viewfinder "
                + seen.count + "/" + seen.total + ", R gain " + (float) gainRed + ", B gain "
                + (float) gainBlue + ", saturation " + (float) saturation;
        if (Math.abs(logRed) < LEAST_LOG_GAIN && Math.abs(logBlue) < LEAST_LOG_GAIN
                && Math.abs(saturation - 1) < LEAST_SATURATION_CHANGE) {
            Log.i(TAG, report + ", already matching");
            return;
        }

        // White balance gains scaled so a grey keeps its luminance, then saturation around the
        // luminance: m = S(k) * diag(gains), both in linear sRGB
        double norm = LUMA[0] * gainRed + LUMA[1] + LUMA[2] * gainBlue;
        float[] gains = {(float) (gainRed / norm), (float) (1 / norm), (float) (gainBlue / norm)};
        float k = (float) saturation;
        float[] m = new float[9];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                m[i * 3 + j] = ((i == j ? k : 0) + (1 - k) * LUMA[j]) * gains[j];
            }
        }

        int bands = Math.max(1, Runtime.getRuntime().availableProcessors());
        IntStream.range(0, bands).parallel().forEach(band -> {
            IntBuffer rows = photo.duplicate();
            int[] line = new int[width];
            for (int y = band * height / bands, end = (band + 1) * height / bands; y < end; y++) {
                rows.position(y * width);
                rows.get(line);
                for (int x = 0; x < width; x++) {
                    int p = line[x];
                    float r = TO_LINEAR[p & 255];
                    float g = TO_LINEAR[p >>> 8 & 255];
                    float b = TO_LINEAR[p >>> 16 & 255];
                    line[x] = p & 0xFF000000
                            | encode(m[6] * r + m[7] * g + m[8] * b) << 16
                            | encode(m[3] * r + m[4] * g + m[5] * b) << 8
                            | encode(m[0] * r + m[1] * g + m[2] * b);
                }
                rows.position(y * width);
                rows.put(line);
            }
        });
        Log.i(TAG, report + ", " + (SystemClock.elapsedRealtime() - start) + " ms");
    }

    private static Cells cells(int width, int height, Source source) {
        int across;
        int down;
        if (width >= height) {
            across = CELLS;
            down = Math.max(1, Math.round((float) CELLS * height / width));
        } else {
            down = CELLS;
            across = Math.max(1, Math.round((float) CELLS * width / height));
        }
        float[] rgb = new float[across * down * 3];
        int count = 0;
        for (int cy = 0; cy < down; cy++) {
            int top = cy * height / down;
            int bottom = (cy + 1) * height / down;
            int stepY = Math.max(1, (bottom - top) / SAMPLES);
            for (int cx = 0; cx < across; cx++) {
                int left = cx * width / across;
                int right = (cx + 1) * width / across;
                int stepX = Math.max(1, (right - left) / SAMPLES);
                float r = 0;
                float g = 0;
                float b = 0;
                int samples = 0;
                int clipped = 0;
                for (int y = top + stepY / 2; y < bottom; y += stepY) {
                    for (int x = left + stepX / 2; x < right; x += stepX) {
                        int p = source.rgb(x, y);
                        int pr = p >>> 16 & 255;
                        int pg = p >>> 8 & 255;
                        int pb = p & 255;
                        if (pr >= CLIPPED_LEVEL || pg >= CLIPPED_LEVEL || pb >= CLIPPED_LEVEL) clipped++;
                        r += TO_LINEAR[pr];
                        g += TO_LINEAR[pg];
                        b += TO_LINEAR[pb];
                        samples++;
                    }
                }
                if (samples == 0 || clipped > MOST_CLIPPED * samples) continue;
                r /= samples;
                g /= samples;
                b /= samples;
                if (r <= 0 || g <= 0 || b <= 0) continue;
                if (LUMA[0] * r + LUMA[1] * g + LUMA[2] * b < DARKEST) continue;
                rgb[count * 3] = r;
                rgb[count * 3 + 1] = g;
                rgb[count * 3 + 2] = b;
                count++;
            }
        }
        return new Cells(rgb, count, across * down);
    }

    /**
     * Mean ln(R/G) and ln(B/G) of the cells, and their mean saturation (the spread of the three
     * channels around the luminance, relative to it), after the gains.
     */
    private static double[] chroma(Cells cells, double gainRed, double gainBlue) {
        double u = 0;
        double v = 0;
        double spread = 0;
        for (int i = 0; i < cells.count; i++) {
            double r = cells.rgb[i * 3] * gainRed;
            double g = cells.rgb[i * 3 + 1];
            double b = cells.rgb[i * 3 + 2] * gainBlue;
            u += Math.log(r / g);
            v += Math.log(b / g);
            double y = LUMA[0] * r + LUMA[1] * g + LUMA[2] * b;
            spread += Math.sqrt(((r - y) * (r - y) + (g - y) * (g - y) + (b - y) * (b - y)) / 3) / y;
        }
        return new double[]{u / cells.count, v / cells.count, spread / cells.count};
    }

    private static int encode(float linear) {
        int i = (int) (linear * ENCODE_STEPS + 0.5f);
        if (i <= 0) return 0;
        if (i >= ENCODE_STEPS) return TO_SRGB[ENCODE_STEPS] & 255;
        return TO_SRGB[i] & 255;
    }

    private static double clamp(double value, double lowest, double highest) {
        return Math.max(lowest, Math.min(highest, value));
    }
}
