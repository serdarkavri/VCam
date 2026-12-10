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
 * rendering are Photon's. What differs is how long a burst takes, the colour lookup table the
 * rendering ends with and, on the front camera, the local contrast. Each camera side has its own
 * profile.
 */
public final class VcamPlus {
    // The preference Photon reads its lookup table from, and what VcamPlus's tables start with
    private static final String LOOK_KEY = "pref_tunable_initial_postlut";
    private static final String LOOK_PREFIX = "vcamplus_";
    // Part of the file name: raise it when a curve or a colour constant changes
    private static final int LOOK_VERSION = 3;
    // Photon's tiled table: 8 x 8 tiles of 64 x 64, one tile per blue level
    private static final int TILES = 8;
    private static final int LEVELS = 64;

    // Output brightness for input brightness. Measured on the S25 Ultra, Photon's photos against
    // the stock camera's of the same scene. The front camera's blacks stop a little above zero, so
    // that the weave of black cloth stays readable. The rear camera goes only half of the way.
    private static final int[] FRONT_TONE_IN = {0, 16, 32, 48, 72, 112, 144, 176, 200, 232, 255};
    private static final int[] FRONT_TONE_OUT = {0, 10, 21, 34, 61, 98, 127, 163, 193, 236, 255};
    private static final int[] REAR_TONE_IN = {0, 40, 72, 112, 160, 210, 255};
    private static final int[] REAR_TONE_OUT = {0, 31, 63, 106, 157, 210, 255};
    // Front camera only: Photon's whites lean to green and its skin to a cool pink
    private static final float FRONT_RED = 1.022f;
    private static final float FRONT_BLUE = 0.97f;
    // Less blue again in the oranges of skin, in full from this much more red than green
    private static final float FRONT_SKIN_BLUE = 0.975f;
    private static final float SKIN_FROM = 0.2f;
    // The warming above is for lit colours: none below the first brightness, all above the second
    private static final float LIT_FROM = 0.25f;
    private static final float LIT_UP_TO = 0.55f;
    // Skin by hue in degrees and by saturation, fading in and out between the pairs of values
    private static final float[] SKIN_HUES = {2, 12, 38, 52};
    private static final float SKIN_VIVIDNESS_FROM = 0.10f;
    private static final float SKIN_VIVIDNESS_UP_TO = 0.22f;
    // Shadowed skin turns olive: a little more red and blue move it towards peach
    private static final float SHADOWED_SKIN_RED = 1.03f;
    private static final float SHADOWED_SKIN_BLUE = 1.08f;
    // Lips and other soft reds, not strong ones such as red cloth: less colour, and less blue
    private static final float[] LIP_HUES = {-30, -8, 6, 16};
    private static final float[] LIP_VIVIDNESS = {0.30f, 0.45f, 0.65f, 0.80f};
    private static final float LIP_SATURATION = 0.73f;
    private static final float LIP_BLUE = 0.93f;
    private static final float FRONT_SATURATION = 0.92f;
    // Strong colours keep nearly all of theirs
    private static final float FRONT_VIVID_SATURATION = 0.97f;
    private static final float MUTED_UP_TO = 0.45f;
    private static final float VIVID_FROM = 0.80f;
    // Black cloth comes out greenish: colour fades below this brightness, except in skin
    private static final float SHADOWS_BELOW = 0.30f;
    private static final float SHADOW_SATURATION = 0.2f;
    // Bright skin and window light lose colour gradually towards white
    private static final float HIGHLIGHTS_FROM = 0.72f;
    private static final float HIGHLIGHT_SATURATION = 0.65f;
    // Photon's local Laplacian filter on the front camera: more of the contrast of face contours
    // and folds of cloth, and less flattening of large differences. Photon's own are 0.2, 0, 0.
    private static final String[][] FRONT_LOCAL_CONTRAST = {
            {"pref_tunable_locallaplacian2_detail", "0.3"},
            {"pref_tunable_locallaplacian2_highlights", "0.5"},
            {"pref_tunable_locallaplacian2_shadows", "0.5"},
    };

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
     * Sets up the next rendering for the camera side: VcamPlus's lookup table, if one is named,
     * and its local contrast. Anything an earlier VcamPlus shot set and this one does not is
     * removed, which leaves Photon's own.
     */
    @WorkerThread
    static void select(Context context, String look, boolean front) {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        SharedPreferences.Editor editor = preferences.edit();
        if (look != null) {
            editor.putString(LOOK_KEY, look);
        } else if (preferences.getString(LOOK_KEY, "").startsWith(LOOK_PREFIX)) {
            editor.remove(LOOK_KEY);
        }
        for (String[] setting : FRONT_LOCAL_CONTRAST) {
            if (look != null && front) {
                editor.putString(setting[0], setting[1]);
            } else {
                editor.remove(setting[0]);
            }
        }
        editor.commit();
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
        if (front) frontColour(rgb, luma);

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

    // Hue and saturation of one colour of the front camera. Its brightness stays.
    private static void frontColour(float[] rgb, float luma) {
        float highest = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        float lowest = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
        float vividness = (highest - lowest) / highest;
        // Skin and lips are among the colours with red as their strongest channel
        float skin = 0;
        float lips = 0;
        if (rgb[0] == highest && highest > lowest) {
            float hue = 60 * (rgb[1] - rgb[2]) / (highest - lowest);
            skin = within(SKIN_HUES, hue)
                    * smooth(SKIN_VIVIDNESS_FROM, SKIN_VIVIDNESS_UP_TO, vividness);
            lips = within(LIP_HUES, hue) * within(LIP_VIVIDNESS, vividness);
        }
        float lit = smooth(LIT_FROM, LIT_UP_TO, luma);

        rgb[0] *= 1 + (FRONT_RED - 1) * lit;
        rgb[2] *= 1 + (FRONT_BLUE - 1) * lit;
        if (rgb[0] > rgb[1] && rgb[1] >= rgb[2]) {
            float orange = Math.min(1, (rgb[0] - rgb[1]) / rgb[0] / SKIN_FROM);
            rgb[2] *= 1 - (1 - FRONT_SKIN_BLUE) * orange * lit;
        }
        float shadowedSkin = skin * (1 - lit);
        rgb[0] *= 1 + (SHADOWED_SKIN_RED - 1) * shadowedSkin;
        rgb[2] *= 1 + (SHADOWED_SKIN_BLUE - 1) * shadowedSkin;
        rgb[2] *= 1 - (1 - LIP_BLUE) * lips;
        scale(rgb, luma / luma(rgb));

        highest = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        lowest = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
        float vivid = ((highest - lowest) / highest - MUTED_UP_TO) / (VIVID_FROM - MUTED_UP_TO);
        float saturation = FRONT_SATURATION + (FRONT_VIVID_SATURATION - FRONT_SATURATION)
                * Math.max(0, Math.min(1, vivid));
        saturation *= 1 - (1 - LIP_SATURATION) * lips;
        float shadow = (1 - SHADOW_SATURATION) * Math.max(0, 1 - luma / SHADOWS_BELOW);
        saturation *= 1 - shadow * (1 - skin);
        saturation *= 1 - (1 - HIGHLIGHT_SATURATION) * smooth(HIGHLIGHTS_FROM, 1, luma);
        for (int i = 0; i < 3; i++) rgb[i] = luma + saturation * (rgb[i] - luma);
    }

    // 0 up to the first value, 1 from the second, a smooth step between them
    private static float smooth(float from, float to, float value) {
        float t = Math.max(0, Math.min(1, (value - from) / (to - from)));
        return t * t * (3 - 2 * t);
    }

    // 1 between the middle two values, falling to 0 at the outer ones
    private static float within(float[] edges, float value) {
        return smooth(edges[0], edges[1], value) * (1 - smooth(edges[2], edges[3], value));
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
