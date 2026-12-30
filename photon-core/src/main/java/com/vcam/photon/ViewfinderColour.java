package com.vcam.photon;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.stream.IntStream;

/**
 * Gives a rendered VcamPlus photo the colour of the viewfinder at the shutter press: the camera's
 * own white balance and colour rendering, which the shot was framed with. Brightness and tone stay
 * the engine's.
 *
 * <p>Both images are averaged into cells, which drops the viewfinder's noise. The photo's cells are
 * then laid over the viewfinder's: every turn and mirroring, a range of scales and small shifts,
 * scored by the correlation of their log luminance. Cell pairs from the best placement give a
 * white balance (near-neutral cells count most) and a 3x3 colour matrix in linear sRGB, fitted to
 * each pair's chromaticity so that the two images' different tone curves drop out. A neutral in
 * the photo thus ends up as neutral as it was on the screen, which the mean colour of the whole
 * frame does not ensure. When the images do not line up clearly, the photo keeps its own colour.
 */
final class ViewfinderColour {
    private static final String TAG = "ViewfinderColour";

    // Cells along the longer side of each image: the coarse grid finds the placement, the fine one
    // refines it and gives the colour pairs
    private static final int COARSE_CELLS = 24;
    private static final int FINE_CELLS = 64;
    // Samples along a cell's side at most: plenty for a mean, and quick on a 12 MP photo
    private static final int SAMPLES = 8;
    // A cell counts when its linear luminance is at least this (sRGB about 18), and when no more
    // than this share of its samples has a channel at CLIPPED_LEVEL or above
    private static final float DARKEST = 0.006f;
    private static final int CLIPPED_LEVEL = 250;
    private static final float MOST_CLIPPED = 0.02f;

    // Placements searched: the photo's size relative to the viewfinder (1 when both show the same
    // area), and shifts of up to this many coarse cells
    private static final double LEAST_SCALE = 0.75;
    private static final double MOST_SCALE = 1.4;
    private static final int SCALE_STEPS = 15;
    private static final int MOST_SHIFT = 3;
    // A placement counts when this share of the photo's usable cells lands on usable viewfinder
    // cells, and at least MIN_OVERLAP cells
    private static final double LEAST_OVERLAP = 0.4;
    private static final int MIN_OVERLAP = 30;
    // The images line up when the best placement correlates at least this well, and better by
    // this margin than any placement with another turn or mirroring
    private static final double LEAST_CORRELATION = 0.75;
    private static final double LEAST_MARGIN = 0.05;
    private static final int LEAST_PAIRS = 200;

    // A cell whose log luminance differs from a neighbour's by this much sits on an edge, where a
    // small misplacement changes its colour: its weight halves
    private static final double EDGE = 0.15;
    // Chromatic spread (around 1, per channel over luminance) at which a viewfinder cell's weight
    // in the white balance halves: near-neutral cells set it
    private static final double NEUTRAL_SPREAD = 0.12;
    // Robust scales: a white balance pair this far (in log chroma) from the estimate, or a matrix
    // pair this many residual sigmas off, counts half
    private static final double GAIN_OUTLIER = 0.06;
    private static final double MATRIX_OUTLIER = 2.4;
    // Pull of the matrix towards the white balance alone, as a share of the pairs' weight: it
    // holds the directions a scene with few colours leaves open
    private static final double RIDGE = 0.02;
    // The furthest the white balance may move, as the natural log of a gain (about 0.6x to 1.65x),
    // and the furthest a matrix entry may stray from it
    private static final double MOST_LOG_GAIN = 0.5;
    private static final double MOST_MATRIX_CHANGE = 0.4;
    // Matrices closer than this to the identity are left out
    private static final double LEAST_CHANGE = 0.01;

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

    /** Linear RGB means of an image's cells, row by row, and their log luminance. */
    private static final class Grid {
        final int across;
        final int down;
        final float[] rgb;
        // NaN where the cell is too dark or clipped to use
        final float[] logY;

        Grid(int across, int down) {
            this.across = across;
            this.down = down;
            rgb = new float[across * down * 3];
            logY = new float[across * down];
            Arrays.fill(logY, Float.NaN);
        }
    }

    /**
     * Where the photo lies on the viewfinder: turned clockwise by [turn] quarters after an optional
     * mirroring, centred, sized [scale] times the viewfinder's area, then shifted by a share of the
     * viewfinder's longer side.
     */
    private static final class Placement {
        final int turn;
        final boolean mirror;
        final double scale;
        final double dx;
        final double dy;

        Placement(int turn, boolean mirror, double scale, double dx, double dy) {
            this.turn = turn;
            this.mirror = mirror;
            this.scale = scale;
            this.dx = dx;
            this.dy = dy;
        }

        Placement moved(double scaleBy, double x, double y) {
            return new Placement(turn, mirror, scale * scaleBy, dx + x, dy + y);
        }
    }

    /** A placement and its correlation; NaN correlation when it was not usable. */
    private static final class Fit {
        final Placement placement;
        final double correlation;

        Fit(Placement placement, double correlation) {
            this.placement = placement;
            this.correlation = correlation;
        }

        boolean beats(Fit other) {
            return !Double.isNaN(correlation) && (other == null
                    || Double.isNaN(other.correlation) || correlation > other.correlation);
        }
    }

    /** The photo and viewfinder sizes in pixels, which every placement maps between. */
    private static final class Frames {
        final int photoWidth;
        final int photoHeight;
        final int shownWidth;
        final int shownHeight;

        Frames(int photoWidth, int photoHeight, int shownWidth, int shownHeight) {
            this.photoWidth = photoWidth;
            this.photoHeight = photoHeight;
            this.shownWidth = shownWidth;
            this.shownHeight = shownHeight;
        }

        /** The centre of [photo]'s cell (cx, cy) in [shown]'s cell coordinates, into [out]. */
        void place(Placement p, Grid photo, int cx, int cy, Grid shown, double[] out) {
            double u = (cx + 0.5) / photo.across;
            double v = (cy + 0.5) / photo.down;
            if (p.mirror) u = 1 - u;
            double ru;
            double rv;
            int turnedWidth = photoWidth;
            int turnedHeight = photoHeight;
            switch (p.turn) {
                case 0:
                    ru = u;
                    rv = v;
                    break;
                case 1:
                    ru = 1 - v;
                    rv = u;
                    turnedWidth = photoHeight;
                    turnedHeight = photoWidth;
                    break;
                case 2:
                    ru = 1 - u;
                    rv = 1 - v;
                    break;
                default:
                    ru = v;
                    rv = 1 - u;
                    turnedWidth = photoHeight;
                    turnedHeight = photoWidth;
                    break;
            }
            double size = Math.sqrt((double) shownWidth * shownHeight
                    / ((double) turnedWidth * turnedHeight)) * p.scale;
            double longer = Math.max(shownWidth, shownHeight);
            double x = shownWidth / 2.0 + p.dx * longer + (ru - 0.5) * turnedWidth * size;
            double y = shownHeight / 2.0 + p.dy * longer + (rv - 0.5) * turnedHeight * size;
            out[0] = x / shownWidth * shown.across - 0.5;
            out[1] = y / shownHeight * shown.down - 0.5;
        }
    }

    /**
     * Recolours [pixels], the photo's RGBA_8888 rows, in place.
     *
     * @param viewfinder the viewfinder as it was shown, in any orientation
     * @return what was done, for the photo's description
     */
    static String match(ByteBuffer pixels, int width, int height, Bitmap viewfinder) {
        return match(pixels, width, height, viewfinder, MOST_MATRIX_CHANGE);
    }

    static String match(ByteBuffer pixels, int width, int height, Bitmap viewfinder,
                        double maxMatrixChange) {
        long start = SystemClock.elapsedRealtime();
        IntBuffer photo = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        if (photo.capacity() < width * height) {
            throw new IllegalArgumentException("Rendered photo smaller than " + width + "x" + height);
        }
        Bitmap shown = viewfinder.getConfig() == Bitmap.Config.HARDWARE
                ? viewfinder.copy(Bitmap.Config.ARGB_8888, false)
                : viewfinder;
        int fullWidth = shown.getWidth();
        int[] seenPixels = new int[fullWidth * shown.getHeight()];
        shown.getPixels(seenPixels, 0, fullWidth, 0, 0, fullWidth, shown.getHeight());
        // The preview fills only part of the view; the rest is empty
        int[] area = content(seenPixels, fullWidth, shown.getHeight());
        int left = area[0];
        int top = area[1];
        int shownWidth = area[2] - left;
        int shownHeight = area[3] - top;
        if (shownWidth < 16 || shownHeight < 16) {
            return report("kept own colour: empty viewfinder", start);
        }

        // RGBA bytes read little-endian are 0xAABBGGRR
        Source photoSource = (x, y) -> {
            int p = photo.get(y * width + x);
            return (p & 255) << 16 | (p >>> 8 & 255) << 8 | (p >>> 16 & 255);
        };
        Source seenSource = (x, y) -> seenPixels[(top + y) * fullWidth + left + x];
        Frames frames = new Frames(width, height, shownWidth, shownHeight);

        // Every turn and mirroring on the coarse grids
        Grid photoCoarse = grid(width, height, COARSE_CELLS, photoSource);
        Grid seenCoarse = grid(shownWidth, shownHeight, COARSE_CELLS, seenSource);
        Fit[] byTurn = IntStream.range(0, 8).parallel()
                .mapToObj(o -> searchTurn(o & 3, o >= 4, frames, photoCoarse, seenCoarse))
                .toArray(Fit[]::new);
        Fit coarse = null;
        for (Fit fit : byTurn) {
            if (fit.beats(coarse)) coarse = fit;
        }
        if (coarse == null) {
            return report("kept own colour: no placement overlaps", start);
        }
        double nextTurn = -1;
        for (Fit fit : byTurn) {
            if (fit != coarse && !Double.isNaN(fit.correlation)) {
                nextTurn = Math.max(nextTurn, fit.correlation);
            }
        }

        // Refined on the fine grids
        Grid photoFine = grid(width, height, FINE_CELLS, photoSource);
        Grid seenFine = grid(shownWidth, shownHeight, FINE_CELLS, seenSource);
        Fit fine = refine(coarse.placement, 0.01, 2, 1.0 / (2 * FINE_CELLS), 4, frames, photoFine,
                seenFine);
        fine = refine(fine.placement, 0.005, 1, 1.0 / (4 * FINE_CELLS), 1, frames, photoFine,
                seenFine);
        Placement p = fine.placement;
        String placement = String.format(Locale.ROOT,
                "turn %d%s scale %.3f shift %.3f,%.3f correlation %.3f (other turn %.3f)",
                p.turn * 90, p.mirror ? " mirrored" : "", p.scale, p.dx, p.dy, fine.correlation,
                nextTurn);
        if (Double.isNaN(fine.correlation) || fine.correlation < LEAST_CORRELATION
                || coarse.correlation - nextTurn < LEAST_MARGIN) {
            return report("kept own colour: no clear match, " + placement, start);
        }

        Pairs pairs = pairs(p, frames, photoFine, seenFine);
        if (pairs.count < LEAST_PAIRS) {
            return report("kept own colour: " + pairs.count + " pairs, " + placement, start);
        }
        double[][] gains = whiteBalance(pairs);
        double[][] matrix = colourMatrix(pairs, gains, maxMatrixChange);
        double[][] identity = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
        double errorBefore = pairs.error(identity);
        double errorGains = pairs.error(gains);
        double errorMatrix = pairs.error(matrix);
        double[][] chosen = errorMatrix <= errorGains ? matrix : gains;
        String fitted = String.format(Locale.ROOT,
                "%s, %d pairs, gains %.3f %.3f %.3f, error %.4f gains %.4f matrix %.4f, %s",
                placement, pairs.count, gains[0][0], gains[1][1], gains[2][2], errorBefore,
                errorGains, errorMatrix, Arrays.deepToString(round(chosen)));
        if (Math.min(errorGains, errorMatrix) >= errorBefore) {
            return report("kept own colour: no fit helps, " + fitted, start);
        }
        if (largestChange(chosen, identity) < LEAST_CHANGE) {
            return report("already matching, " + fitted, start);
        }
        apply(photo, width, height, chosen);
        return report(fitted, start);
    }

    private static String report(String text, long start) {
        String line = text + ", " + (SystemClock.elapsedRealtime() - start) + " ms";
        Log.i(TAG, line);
        return line;
    }

    /** Left, top, right and bottom (exclusive) of the pixels that are not empty or black. */
    private static int[] content(int[] pixels, int width, int height) {
        int top = 0;
        while (top < height && emptyLine(pixels, top * width, 1, width)) top++;
        int bottom = height;
        while (bottom > top && emptyLine(pixels, (bottom - 1) * width, 1, width)) bottom--;
        int left = 0;
        while (left < width && emptyLine(pixels, top * width + left, width, bottom - top)) left++;
        int right = width;
        while (right > left && emptyLine(pixels, top * width + right - 1, width, bottom - top)) right--;
        return new int[]{left, top, right, bottom};
    }

    // Every fourth pixel along a row or column is transparent or black
    private static boolean emptyLine(int[] pixels, int first, int stride, int length) {
        for (int i = 0; i < length; i += 4) {
            int p = pixels[first + i * stride];
            if ((p >>> 24) != 0 && (p & 0xFFFFFF) != 0) return false;
        }
        return true;
    }

    private static Grid grid(int width, int height, int cells, Source source) {
        int across;
        int down;
        if (width >= height) {
            across = cells;
            down = Math.max(1, Math.round((float) cells * height / width));
        } else {
            down = cells;
            across = Math.max(1, Math.round((float) cells * width / height));
        }
        Grid grid = new Grid(across, down);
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
                if (samples == 0) continue;
                int i = cy * across + cx;
                r /= samples;
                g /= samples;
                b /= samples;
                grid.rgb[i * 3] = r;
                grid.rgb[i * 3 + 1] = g;
                grid.rgb[i * 3 + 2] = b;
                float luminance = LUMA[0] * r + LUMA[1] * g + LUMA[2] * b;
                if (clipped > MOST_CLIPPED * samples || r <= 0 || g <= 0 || b <= 0
                        || luminance < DARKEST) {
                    continue;
                }
                grid.logY[i] = (float) Math.log(luminance);
            }
        }
        return grid;
    }

    /**
     * Bilinear sample of [grid] at cell coordinates (fx, fy): its log luminance, and its linear
     * RGB into [rgb] when given. NaN when any of the four cells is outside or unusable.
     */
    private static float sample(Grid grid, double fx, double fy, float[] rgb) {
        int x0 = (int) Math.floor(fx);
        int y0 = (int) Math.floor(fy);
        if (x0 < 0 || y0 < 0 || x0 + 1 >= grid.across || y0 + 1 >= grid.down) return Float.NaN;
        int i00 = y0 * grid.across + x0;
        int i01 = i00 + 1;
        int i10 = i00 + grid.across;
        int i11 = i10 + 1;
        float l00 = grid.logY[i00];
        float l01 = grid.logY[i01];
        float l10 = grid.logY[i10];
        float l11 = grid.logY[i11];
        if (Float.isNaN(l00) || Float.isNaN(l01) || Float.isNaN(l10) || Float.isNaN(l11)) {
            return Float.NaN;
        }
        float ax = (float) (fx - x0);
        float ay = (float) (fy - y0);
        float w00 = (1 - ax) * (1 - ay);
        float w01 = ax * (1 - ay);
        float w10 = (1 - ax) * ay;
        float w11 = ax * ay;
        if (rgb != null) {
            for (int c = 0; c < 3; c++) {
                rgb[c] = w00 * grid.rgb[i00 * 3 + c] + w01 * grid.rgb[i01 * 3 + c]
                        + w10 * grid.rgb[i10 * 3 + c] + w11 * grid.rgb[i11 * 3 + c];
            }
        }
        return w00 * l00 + w01 * l01 + w10 * l10 + w11 * l11;
    }

    /** Correlation of log luminance over the cells both images can use, NaN when too few. */
    private static double correlation(Placement p, Frames frames, Grid photo, Grid shown) {
        double[] at = new double[2];
        double sa = 0;
        double sb = 0;
        double saa = 0;
        double sbb = 0;
        double sab = 0;
        int n = 0;
        int usable = 0;
        for (int cy = 0; cy < photo.down; cy++) {
            for (int cx = 0; cx < photo.across; cx++) {
                float a = photo.logY[cy * photo.across + cx];
                if (Float.isNaN(a)) continue;
                usable++;
                frames.place(p, photo, cx, cy, shown, at);
                float b = sample(shown, at[0], at[1], null);
                if (Float.isNaN(b)) continue;
                sa += a;
                sb += b;
                saa += a * a;
                sbb += b * b;
                sab += a * b;
                n++;
            }
        }
        if (n < MIN_OVERLAP || n < LEAST_OVERLAP * usable) return Double.NaN;
        double va = saa - sa * sa / n;
        double vb = sbb - sb * sb / n;
        double vab = sab - sa * sb / n;
        if (va <= 1e-9 || vb <= 1e-9) return Double.NaN;
        return vab / Math.sqrt(va * vb);
    }

    private static Fit searchTurn(int turn, boolean mirror, Frames frames, Grid photo, Grid shown) {
        Fit best = new Fit(new Placement(turn, mirror, 1, 0, 0), Double.NaN);
        for (int s = 0; s < SCALE_STEPS; s++) {
            double scale = LEAST_SCALE
                    * Math.pow(MOST_SCALE / LEAST_SCALE, (double) s / (SCALE_STEPS - 1));
            for (int iy = -MOST_SHIFT; iy <= MOST_SHIFT; iy++) {
                for (int ix = -MOST_SHIFT; ix <= MOST_SHIFT; ix++) {
                    Placement p = new Placement(turn, mirror, scale, (double) ix / COARSE_CELLS,
                            (double) iy / COARSE_CELLS);
                    Fit fit = new Fit(p, correlation(p, frames, photo, shown));
                    if (fit.beats(best)) best = fit;
                }
            }
        }
        return best;
    }

    // Scales within [scaleSteps] steps of [scaleStep] (log) and shifts within [shiftSteps] steps
    // of [shiftStep] around [around]
    private static Fit refine(Placement around, double scaleStep, int scaleSteps, double shiftStep,
                              int shiftSteps, Frames frames, Grid photo, Grid shown) {
        int side = 2 * shiftSteps + 1;
        int count = (2 * scaleSteps + 1) * side * side;
        return IntStream.range(0, count).parallel().mapToObj(k -> {
            int s = k / (side * side) - scaleSteps;
            int iy = k / side % side - shiftSteps;
            int ix = k % side - shiftSteps;
            Placement p = around.moved(Math.exp(s * scaleStep), ix * shiftStep, iy * shiftStep);
            return new Fit(p, correlation(p, frames, photo, shown));
        }).reduce(new Fit(around, Double.NaN), (a, b) -> b.beats(a) ? b : a);
    }

    /**
     * The photo's and the viewfinder's chromaticity per usable cell pair: linear RGB over
     * luminance, so the two tone curves drop out.
     */
    private static final class Pairs {
        final double[][] photo;
        final double[][] shown;
        // Lower on edges
        final double[] weight;
        // Near 1 for a neutral viewfinder cell, lower the more colourful it is
        final double[] neutral;
        int count;

        Pairs(int capacity) {
            photo = new double[capacity][];
            shown = new double[capacity][];
            weight = new double[capacity];
            neutral = new double[capacity];
        }

        /** Weighted root mean square difference after [m]. */
        double error(double[][] m) {
            double sum = 0;
            double total = 0;
            for (int i = 0; i < count; i++) {
                double[] x = photo[i];
                for (int c = 0; c < 3; c++) {
                    double d = m[c][0] * x[0] + m[c][1] * x[1] + m[c][2] * x[2] - shown[i][c];
                    sum += weight[i] * d * d;
                }
                total += weight[i];
            }
            return Math.sqrt(sum / (3 * total));
        }
    }

    private static Pairs pairs(Placement p, Frames frames, Grid photo, Grid shown) {
        Pairs pairs = new Pairs(photo.across * photo.down);
        double[] at = new double[2];
        float[] seen = new float[3];
        for (int cy = 1; cy + 1 < photo.down; cy++) {
            for (int cx = 1; cx + 1 < photo.across; cx++) {
                int i = cy * photo.across + cx;
                float own = photo.logY[i];
                if (Float.isNaN(own)) continue;
                frames.place(p, photo, cx, cy, shown, at);
                if (Float.isNaN(sample(shown, at[0], at[1], seen))) continue;
                double step = 0;
                for (int j : new int[]{i - 1, i + 1, i - photo.across, i + photo.across}) {
                    float other = photo.logY[j];
                    step = Math.max(step, Float.isNaN(other) ? 1 : Math.abs(other - own));
                }
                double[] x = new double[3];
                double[] y = new double[3];
                double photoLuminance = 0;
                double shownLuminance = 0;
                for (int c = 0; c < 3; c++) {
                    photoLuminance += LUMA[c] * photo.rgb[i * 3 + c];
                    shownLuminance += LUMA[c] * seen[c];
                }
                double spread = 0;
                for (int c = 0; c < 3; c++) {
                    x[c] = photo.rgb[i * 3 + c] / photoLuminance;
                    y[c] = seen[c] / shownLuminance;
                    spread += (y[c] - 1) * (y[c] - 1);
                }
                spread = Math.sqrt(spread / 3) / NEUTRAL_SPREAD;
                int k = pairs.count++;
                pairs.photo[k] = x;
                pairs.shown[k] = y;
                pairs.weight[k] = 1 / (1 + (step / EDGE) * (step / EDGE));
                pairs.neutral[k] = 1 / (1 + spread * spread);
            }
        }
        return pairs;
    }

    /**
     * Red and blue gains that bring the photo's near-neutral cells to the viewfinder's, as a
     * diagonal matrix that keeps a grey's luminance.
     */
    private static double[][] whiteBalance(Pairs pairs) {
        double du = 0;
        double dv = 0;
        for (int round = 0; round < 6; round++) {
            double su = 0;
            double sv = 0;
            double total = 0;
            for (int i = 0; i < pairs.count; i++) {
                double[] x = pairs.photo[i];
                double[] y = pairs.shown[i];
                double u = Math.log(y[0] / y[1]) - Math.log(x[0] / x[1]);
                double v = Math.log(y[2] / y[1]) - Math.log(x[2] / x[1]);
                double off = Math.hypot(u - du, v - dv) / GAIN_OUTLIER;
                double w = pairs.weight[i] * pairs.neutral[i] * (round == 0 ? 1 : 1 / (1 + off * off));
                su += w * u;
                sv += w * v;
                total += w;
            }
            du = su / total;
            dv = sv / total;
        }
        double red = Math.exp(clamp(du, -MOST_LOG_GAIN, MOST_LOG_GAIN));
        double blue = Math.exp(clamp(dv, -MOST_LOG_GAIN, MOST_LOG_GAIN));
        double norm = LUMA[0] * red + LUMA[1] + LUMA[2] * blue;
        return new double[][]{{red / norm, 0, 0}, {0, 1 / norm, 0}, {0, 0, blue / norm}};
    }

    /**
     * A 3x3 matrix taking the photo's chromaticities to the viewfinder's, held towards [gains]
     * where the scene says little, robust to pairs that do not match (motion, misplacement).
     */
    private static double[][] colourMatrix(Pairs pairs, double[][] gains, double maxMatrixChange) {
        int n = pairs.count;
        double[][] m = {gains[0].clone(), gains[1].clone(), gains[2].clone()};
        double[] robust = new double[n];
        Arrays.fill(robust, 1);
        double[] residual = new double[n];
        for (int round = 0; round < 5; round++) {
            double[][] a = new double[3][3];
            double[][] b = new double[3][3];
            double total = 0;
            for (int i = 0; i < n; i++) {
                double[] x = pairs.photo[i];
                double[] y = pairs.shown[i];
                double w = pairs.weight[i] * (1 + pairs.neutral[i]) * robust[i];
                total += w;
                for (int r = 0; r < 3; r++) {
                    for (int c = 0; c < 3; c++) {
                        a[r][c] += w * x[r] * x[c];
                        b[c][r] += w * x[r] * y[c];
                    }
                }
            }
            double ridge = RIDGE * total;
            for (int r = 0; r < 3; r++) a[r][r] += ridge;
            for (int c = 0; c < 3; c++) {
                double[] rhs = new double[3];
                for (int r = 0; r < 3; r++) rhs[r] = b[c][r] + ridge * gains[c][r];
                double[] row = solve(a, rhs);
                if (row == null) return gains;
                m[c] = row;
            }
            for (int i = 0; i < n; i++) {
                double[] x = pairs.photo[i];
                double sum = 0;
                for (int c = 0; c < 3; c++) {
                    double d = m[c][0] * x[0] + m[c][1] * x[1] + m[c][2] * x[2] - pairs.shown[i][c];
                    sum += d * d;
                }
                residual[i] = Math.sqrt(sum);
            }
            double[] sorted = residual.clone();
            Arrays.sort(sorted);
            double sigma = Math.max(0.01, 1.4826 * sorted[n / 2]) * MATRIX_OUTLIER;
            for (int i = 0; i < n; i++) {
                double off = residual[i] / sigma;
                robust[i] = 1 / (1 + off * off);
            }
        }
        // A grey keeps its luminance
        double grey = 0;
        for (int c = 0; c < 3; c++) grey += LUMA[c] * (m[c][0] + m[c][1] + m[c][2]);
        for (int c = 0; c < 3; c++) {
            for (int r = 0; r < 3; r++) m[c][r] /= grey;
        }
        // No entry strays further than maxMatrixChange from the white balance alone
        double change = largestChange(m, gains);
        if (change > maxMatrixChange) {
            double keep = maxMatrixChange / change;
            for (int c = 0; c < 3; c++) {
                for (int r = 0; r < 3; r++) m[c][r] = gains[c][r] + keep * (m[c][r] - gains[c][r]);
            }
        }
        return m;
    }

    // Cramer's rule; null when [a] is singular
    private static double[] solve(double[][] a, double[] b) {
        double det = det(a[0][0], a[0][1], a[0][2], a[1][0], a[1][1], a[1][2], a[2][0], a[2][1], a[2][2]);
        if (Math.abs(det) < 1e-12) return null;
        return new double[]{
                det(b[0], a[0][1], a[0][2], b[1], a[1][1], a[1][2], b[2], a[2][1], a[2][2]) / det,
                det(a[0][0], b[0], a[0][2], a[1][0], b[1], a[1][2], a[2][0], b[2], a[2][2]) / det,
                det(a[0][0], a[0][1], b[0], a[1][0], a[1][1], b[1], a[2][0], a[2][1], b[2]) / det,
        };
    }

    private static double det(double a, double b, double c, double d, double e, double f,
                              double g, double h, double i) {
        return a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
    }

    private static double largestChange(double[][] m, double[][] from) {
        double largest = 0;
        for (int c = 0; c < 3; c++) {
            for (int r = 0; r < 3; r++) largest = Math.max(largest, Math.abs(m[c][r] - from[c][r]));
        }
        return largest;
    }

    private static double[][] round(double[][] m) {
        double[][] out = new double[3][3];
        for (int c = 0; c < 3; c++) {
            for (int r = 0; r < 3; r++) out[c][r] = Math.round(m[c][r] * 1000) / 1000.0;
        }
        return out;
    }

    // [m] on every pixel in linear sRGB
    private static void apply(IntBuffer photo, int width, int height, double[][] matrix) {
        float[] m = new float[9];
        for (int c = 0; c < 3; c++) {
            for (int r = 0; r < 3; r++) m[c * 3 + r] = (float) matrix[c][r];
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
                    float mr = m[0] * r + m[1] * g + m[2] * b;
                    float mg = m[3] * r + m[4] * g + m[5] * b;
                    float mb = m[6] * r + m[7] * g + m[8] * b;
                    float inMin = Math.min(r, Math.min(g, b));
                    if (inMin > 0.78f) {
                        float t = Math.min(1f, (inMin - 0.78f) / 0.19f);
                        float fade = t * t * (3f - 2f * t);
                        mr += (r - mr) * fade;
                        mg += (g - mg) * fade;
                        mb += (b - mb) * fade;
                    }
                    float peak = Math.max(mr, Math.max(mg, mb));
                    if (peak > 1f) {
                        float yOut = LUMA[0] * mr + LUMA[1] * mg + LUMA[2] * mb;
                        if (yOut < 1f && peak > yOut + 1e-5f) {
                            float keep = Math.max(0f, (1f - yOut) / (peak - yOut));
                            mr = yOut + (mr - yOut) * keep;
                            mg = yOut + (mg - yOut) * keep;
                            mb = yOut + (mb - yOut) * keep;
                        }
                    }
                    line[x] = p & 0xFF000000
                            | encode(mb) << 16
                            | encode(mg) << 8
                            | encode(mr);
                }
                rows.position(y * width);
                rows.put(line);
            }
        });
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
