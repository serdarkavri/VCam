package com.vcam.photon;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.hardware.camera2.CameraCharacteristics;

import androidx.annotation.WorkerThread;
import androidx.preference.PreferenceManager;

import com.particlesdevs.photoncamera.processing.parameters.ExposureIndex;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunablePngPreference;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * VcamPlus: the PhotonCamera engine with a quicker burst and a look of its own. The merge and the
 * rendering are Photon's. What differs is how long a burst takes, and the colour lookup table the
 * rendering ends with.
 */
public final class VcamPlus {
    // The preference Photon reads its lookup table from, and what VcamPlus's tables start with
    private static final String LOOK_KEY = "pref_tunable_initial_postlut";
    private static final String LOOK_PREFIX = "vcamplus_";
    // Part of the file name: raise it when a curve or a colour constant changes
    private static final int LOOK_VERSION = 1;
    // Photon's tiled table: 8 x 8 tiles of 64 x 64, one tile per blue level
    private static final int TILES = 8;
    private static final int LEVELS = 64;

    // Output brightness for input brightness. Measured on the S25 Ultra, Photon's photos against
    // the stock camera's of the same scene: Photon lifts the shadows far above them, on the front
    // camera most. The rear camera goes only half of the way.
    private static final int[] FRONT_TONE_IN = {0, 16, 40, 72, 112, 144, 176, 200, 255};
    private static final int[] FRONT_TONE_OUT = {0, 5, 20, 56, 103, 138, 178, 204, 255};
    private static final int[] REAR_TONE_IN = {0, 40, 72, 112, 160, 210, 255};
    private static final int[] REAR_TONE_OUT = {0, 31, 63, 106, 157, 210, 255};
    // Front camera only: Photon's whites lean to green and its skin and soft colours run strong
    private static final float FRONT_RED = 1.035f;
    private static final float FRONT_BLUE = 1.008f;
    private static final float FRONT_SATURATION = 0.76f;
    // Strong colours keep nearly all of theirs
    private static final float FRONT_VIVID_SATURATION = 0.94f;
    private static final float MUTED_UP_TO = 0.45f;
    private static final float VIVID_FROM = 0.80f;

    private static final int NIGHT_FRAMES = 12;
    private static final int PHOTO_FRAMES = 8;
    // The front camera has no optical stabilization: shorter frames, a few more of them
    private static final int FRONT_PHOTO_FRAMES = 10;
    private static final int PHOTO_FEWEST_FRAMES = 6;

    private static final PhotonEngine.Limits LIMITS = new PhotonEngine.Limits(
            ExposureIndex.sec / 8, ExposureIndex.sec / 15,
            ExposureIndex.sec / 15, ExposureIndex.sec / 30) {
        @Override
        int frames(PhotonEngine.Style style, boolean front, int meteredIso, int analogIso,
                   int maxFrames) {
            if (style == PhotonEngine.Style.NIGHT) return Math.min(NIGHT_FRAMES, maxFrames);
            int frames = front ? FRONT_PHOTO_FRAMES : PHOTO_FRAMES;
            // Good light: a quarter of the analog range or less
            if (meteredIso * 4L < analogIso) frames = PHOTO_FEWEST_FRAMES;
            return Math.min(frames, maxFrames);
        }
    };

    private VcamPlus() {
    }

    /**
     * Photon's plan with fewer and, in night mode, shorter frames: a night burst takes about a
     * second and a half instead of Photon's five.
     */
    public static PhotonEngine.Plan plan(PhotonEngine.Style style,
                                         CameraCharacteristics characteristics, float zoom,
                                         long meteredTimeNs, int meteredIso, int maxFrames,
                                         boolean bracketing) {
        return PhotonEngine.plan(style, characteristics, zoom, meteredTimeNs, meteredIso, maxFrames,
                bracketing, LIMITS);
    }

    /** Photon's self test, and whether the lookup tables can be written. */
    @WorkerThread
    public static String selfTest(Context context) {
        StringBuilder report = new StringBuilder(PhotonEngine.selfTest());
        for (boolean front : new boolean[]{true, false}) {
            report.append('\n').append(front ? "Front colours: " : "Rear colours: ");
            try {
                report.append(writeLook(context, front)).append(" OK");
            } catch (IOException e) {
                report.append(e.getMessage());
            }
        }
        return report.toString();
    }

    /**
     * Sets the lookup table for the next rendering: the one named, or none, in which case a table
     * an earlier VcamPlus shot selected is removed.
     */
    @WorkerThread
    static void selectLook(Context context, String name) {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        if (name != null) {
            preferences.edit().putString(LOOK_KEY, name).commit();
        } else if (preferences.getString(LOOK_KEY, "").startsWith(LOOK_PREFIX)) {
            preferences.edit().remove(LOOK_KEY).commit();
        }
    }

    /** Writes the lookup table of the front or the rear camera once and returns its file name. */
    @WorkerThread
    static synchronized String writeLook(Context context, boolean front) throws IOException {
        String name = LOOK_PREFIX + (front ? "front" : "rear") + "_v" + LOOK_VERSION + ".png";
        File directory = TunablePngPreference.getPngsDir(context);
        File file = new File(directory, name);
        if (file.isFile()) return name;
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Unable to create " + directory);
        }

        int side = TILES * LEVELS;
        int[] pixels = new int[side * side];
        float[] rgb = new float[3];
        for (int blue = 0; blue < LEVELS; blue++) {
            for (int green = 0; green < LEVELS; green++) {
                int row = (blue / TILES * LEVELS + green) * side + blue % TILES * LEVELS;
                for (int red = 0; red < LEVELS; red++) {
                    rgb[0] = red / (LEVELS - 1f);
                    rgb[1] = green / (LEVELS - 1f);
                    rgb[2] = blue / (LEVELS - 1f);
                    look(front, rgb);
                    pixels[row + red] = 0xFF000000 | to8Bit(rgb[0]) << 16 | to8Bit(rgb[1]) << 8
                            | to8Bit(rgb[2]);
                }
            }
        }

        // Written aside and renamed, so a cut short write is never taken for a table
        File partial = new File(directory, name + ".tmp");
        Bitmap bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888);
        try (OutputStream out = new FileOutputStream(partial)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw new IOException("Unable to encode " + name);
            }
        } finally {
            bitmap.recycle();
        }
        if (!partial.renameTo(file)) throw new IOException("Unable to save " + name);
        return name;
    }

    // One colour of the table, in place: gamma encoded sRGB, 0 to 1
    private static void look(boolean front, float[] rgb) {
        float luma = luma(rgb);
        if (luma <= 0) return;
        if (front) {
            rgb[0] *= FRONT_RED;
            rgb[2] *= FRONT_BLUE;
            scale(rgb, luma / luma(rgb));

            float highest = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
            float lowest = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
            float vividness = ((highest - lowest) / highest - MUTED_UP_TO)
                    / (VIVID_FROM - MUTED_UP_TO);
            float saturation = FRONT_SATURATION + (FRONT_VIVID_SATURATION - FRONT_SATURATION)
                    * Math.max(0, Math.min(1, vividness));
            for (int i = 0; i < 3; i++) rgb[i] = luma + saturation * (rgb[i] - luma);
        }

        float toned = front
                ? tone(FRONT_TONE_IN, FRONT_TONE_OUT, luma)
                : tone(REAR_TONE_IN, REAR_TONE_OUT, luma);
        scale(rgb, toned / luma);

        // A channel past white pulls the colour towards grey instead of changing its hue
        float highest = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        if (highest > 1 && highest > toned) {
            float keep = Math.max(0, (1 - toned) / (highest - toned));
            for (int i = 0; i < 3; i++) rgb[i] = toned + keep * (rgb[i] - toned);
        }
    }

    // The curve through the points, straight between them
    private static float tone(int[] in, int[] out, float luma) {
        float value = luma * 255;
        for (int i = 1; i < in.length; i++) {
            if (value <= in[i]) {
                float t = (value - in[i - 1]) / (in[i] - in[i - 1]);
                return (out[i - 1] + t * (out[i] - out[i - 1])) / 255;
            }
        }
        return out[out.length - 1] / 255f;
    }

    private static float luma(float[] rgb) {
        return 0.299f * rgb[0] + 0.587f * rgb[1] + 0.114f * rgb[2];
    }

    private static void scale(float[] rgb, float factor) {
        for (int i = 0; i < 3; i++) rgb[i] *= factor;
    }

    private static int to8Bit(float value) {
        return Math.max(0, Math.min(255, Math.round(value * 255)));
    }
}
