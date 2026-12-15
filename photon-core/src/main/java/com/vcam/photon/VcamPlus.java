package com.vcam.photon;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.Face;
import android.util.Log;

import androidx.annotation.WorkerThread;
import androidx.preference.PreferenceManager;

import com.particlesdevs.photoncamera.processing.ImageFrame;
import com.particlesdevs.photoncamera.processing.parameters.ExposureIndex;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunablePngPreference;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * VcamPlus: the PhotonCamera engine with a quicker burst and a look of its own. The merge and the
 * rendering are Photon's. What differs is how long a burst takes, and the colour lookup table the
 * rendering ends with. Each camera side has its own, and a selfie with the face in shade gets one
 * that lifts it.
 */
public final class VcamPlus {
    private static final String TAG = "VcamPlus";
    // The preference Photon reads its lookup table from, and what VcamPlus's tables start with
    private static final String LOOK_KEY = "pref_tunable_initial_postlut";
    private static final String LOOK_PREFIX = "vcamplus_";
    // Part of the file name: raise it when a curve or a colour constant changes
    private static final int LOOK_VERSION = 6;
    // Photon's tiled table: 8 x 8 tiles of 64 x 64, one tile per blue level
    private static final int TILES = 8;
    private static final int LEVELS = 64;

    // Output brightness for input brightness. Front curve rolls off upper skin highlights (176-232)
    // so indoor overhead light does not blow out forehead/cheeks while keeping deep blacks.
    private static final int[] FRONT_TONE_IN = {0, 16, 44, 80, 136, 176, 200, 232, 255};
    private static final int[] FRONT_TONE_OUT = {0, 9, 36, 70, 125, 162, 186, 222, 255};
    private static final int[] REAR_TONE_IN = {0, 40, 72, 112, 160, 210, 255};
    private static final int[] REAR_TONE_OUT = {0, 31, 63, 106, 157, 210, 255};
    // Front camera colour: tame warm red/orange skin cast and orange mouth-corner blotches without
    // shifting neutral white walls.
    private static final float FRONT_SKIN_RED = 0.955f;
    private static final float FRONT_SKIN_BLUE = 1.020f;
    private static final float FRONT_SATURATION = 0.86f;
    // Strong colours keep most of theirs
    private static final float FRONT_VIVID_SATURATION = 0.94f;
    private static final float MUTED_UP_TO = 0.45f;
    private static final float VIVID_FROM = 0.80f;
    // Black cloth comes out greenish/lifted: neutralize shadow colour cast below this brightness
    private static final float SHADOWS_BELOW = 0.28f;
    private static final float SHADOW_SATURATION = 0.25f;
    // Bright skin and highlights roll off chroma earlier to avoid red/pink clipping on cheeks/nose
    private static final float HIGHLIGHTS_FROM = 0.60f;
    private static final float HIGHLIGHT_SATURATION = 0.72f;
    // A selfie's face is lifted only when genuinely backlit/shaded, not in normal indoor light
    private static final float[] FACE_SHADED_BELOW = {0.68f, 0.48f, 0.32f};
    private static final float[] FACE_LIFT_GAMMA = {0.90f, 0.78f, 0.66f};
    // Lifted skin turns red: the share of colour each strength takes out of all but strong colours
    private static final float[] FACE_LIFT_FADE = {0.08f, 0.17f, 0.25f};
    // The lift comes in above the blacks and goes again before the highlights
    private static final float LIFT_FROM = 0.05f;
    private static final float LIFT_FULL_FROM = 0.35f;
    private static final float LIFT_FADES_FROM = 0.45f;
    private static final float LIFT_ENDS_AT = 0.85f;
    // Written by versions 1.17 and 1.18: they deepened the shade on a face lit from behind
    private static final String[] OLD_LOCAL_CONTRAST = {
            "pref_tunable_locallaplacian2_detail",
            "pref_tunable_locallaplacian2_highlights",
            "pref_tunable_locallaplacian2_shadows",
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
                report.append(writeLook(context, front, 0)).append(" OK");
            } catch (IOException e) {
                report.append(e.getMessage());
            }
        }
        return report.toString();
    }

    /**
     * Sets the lookup table of the next rendering: VcamPlus's, if one is named, or Photon's own.
     */
    @WorkerThread
    static void select(Context context, String look) {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        SharedPreferences.Editor editor = preferences.edit();
        if (look != null) {
            editor.putString(LOOK_KEY, look);
        } else if (preferences.getString(LOOK_KEY, "").startsWith(LOOK_PREFIX)) {
            editor.remove(LOOK_KEY);
        }
        for (String key : OLD_LOCAL_CONTRAST) editor.remove(key);
        editor.commit();
    }

    /**
     * How much the face of a selfie wants lifting, 0 to the number of strengths: the light on the
     * middle of the largest face the camera found against the light of the frame, on one RAW
     * frame. 0 also when no face was found.
     */
    @WorkerThread
    static int faceLift(CameraCharacteristics characteristics, CaptureResult result,
                        ImageFrame image) {
        Face[] faces = result.get(CaptureResult.STATISTICS_FACES);
        Rect active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        BlackLevelPattern pattern =
                characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        if (faces == null || faces.length == 0 || active == null || pattern == null
                || image.buffer == null || image.packedBits > 0 || image.binned) {
            Log.d(TAG, "no face to light");
            return 0;
        }
        Rect face = faces[0].getBounds();
        for (Face other : faces) {
            Rect bounds = other.getBounds();
            if ((long) bounds.width() * bounds.height() > (long) face.width() * face.height()) {
                face = bounds;
            }
        }
        // The middle of the face, without hair and background. A zoomed frame was cropped from
        // the centre of the sensor.
        Rect middle = new Rect(face);
        middle.inset(face.width() / 6, face.height() / 6);
        middle.offset(-(active.width() - image.width) / 2, -(active.height() - image.height) / 2);
        if (!middle.intersect(0, 0, image.width, image.height)) return 0;
        Rect frame = new Rect(image.width / 10, image.height / 10,
                image.width - image.width / 10, image.height - image.height / 10);

        ByteBuffer bytes = image.buffer.duplicate().order(ByteOrder.nativeOrder());
        ((java.nio.Buffer) bytes).rewind();
        ShortBuffer pixels = bytes.asShortBuffer();
        if (pixels.capacity() < image.width * image.height) return 0;
        float black = 0;
        for (int i = 0; i < 4; i++) black += pattern.getOffsetForIndex(i % 2, i / 2) / 4f;
        double around = light(pixels, image.width, frame, black);
        if (around <= 0) return 0;
        double share = light(pixels, image.width, middle, black) / around;

        int lift = 0;
        while (lift < FACE_SHADED_BELOW.length && share < FACE_SHADED_BELOW[lift]) lift++;
        Log.d(TAG, "light on the face " + share + " of the frame's, lift " + lift);
        return lift;
    }

    // Mean of the colour filter quads of a part of a RAW frame, black level removed
    private static double light(ShortBuffer pixels, int width, Rect part, float black) {
        // About 10 000 quads, on even rows and columns so the colour filter stays in step
        int step = Math.max(2,
                (int) Math.sqrt((double) part.width() * part.height() / 4 / 10_000) * 2);
        double sum = 0;
        int count = 0;
        for (int y = part.top & ~1; y + 1 < part.bottom; y += step) {
            for (int x = part.left & ~1; x + 1 < part.right; x += step) {
                sum += (pixels.get(y * width + x) & 0xFFFF)
                        + (pixels.get(y * width + x + 1) & 0xFFFF)
                        + (pixels.get((y + 1) * width + x) & 0xFFFF)
                        + (pixels.get((y + 1) * width + x + 1) & 0xFFFF);
                count++;
            }
        }
        return count > 0 ? Math.max(0, sum / count / 4 - black) : 0;
    }

    /** Writes the lookup table of the front or the rear camera once and returns its file name. */
    @WorkerThread
    static synchronized String writeLook(Context context, boolean front, int lift)
            throws IOException {
        return writeLook(context, front, lift, true);
    }

    /**
     * Writes the lookup table of the front or rear camera once and returns its file name, or null
     * when no lookup table is needed (rear camera with Sam Engine handling tone).
     */
    @WorkerThread
    static synchronized String writeLook(Context context, boolean front, int lift, boolean applyTone)
            throws IOException {
        if (!front && lift == 0 && !applyTone) return null;
        String name = LOOK_PREFIX + (front ? "front" : "rear") + "_v" + LOOK_VERSION
                + (applyTone ? "" : "_sam")
                + (lift > 0 ? "_lift" + lift : "") + ".png";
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
                    look(front, lift, applyTone, rgb);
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
    private static void look(boolean front, int lift, boolean applyTone, float[] rgb) {
        float luma = luma(rgb);
        if (luma <= 0) return;
        float weight = lift > 0 ? liftWeight(luma) : 0;
        if (front) frontColour(rgb, luma, lift > 0 ? FACE_LIFT_FADE[lift - 1] * weight : 0);

        // Dark and middle tones raised by a gamma, black and the highlights left as they are
        float lifted = lift > 0
                ? luma + weight * ((float) Math.pow(luma, FACE_LIFT_GAMMA[lift - 1]) - luma)
                : luma;
        float toned = applyTone
                ? (front ? tone(FRONT_TONE_IN, FRONT_TONE_OUT, lifted)
                        : tone(REAR_TONE_IN, REAR_TONE_OUT, lifted))
                : lifted;
        scale(rgb, toned / luma);

        // A channel past white pulls the colour towards grey instead of changing its hue
        float highest = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        if (highest > 1 && highest > toned) {
            float keep = Math.max(0, (1 - toned) / (highest - toned));
            for (int i = 0; i < 3; i++) rgb[i] = toned + keep * (rgb[i] - toned);
        }
    }

    // Hue and saturation of one colour of the front camera. Its brightness stays.
    private static void frontColour(float[] rgb, float luma, float fade) {
        float highest = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        if (highest <= 0) return;

        // Apply red/orange cooling selectively to warm skin/orange hues (R > G > B), leaving
        // neutral white walls and cool tones untouched.
        float warmSkin = smooth(0.02f, 0.14f, (rgb[0] - rgb[1]) / highest)
                * smooth(0.02f, 0.14f, (rgb[1] - rgb[2]) / highest);
        if (warmSkin > 0) {
            rgb[0] *= 1f - (1f - FRONT_SKIN_RED) * warmSkin;
            rgb[2] *= 1f + (FRONT_SKIN_BLUE - 1f) * warmSkin;
            float newLuma = luma(rgb);
            if (newLuma > 0) scale(rgb, luma / newLuma);
        }

        highest = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        float lowest = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
        float vivid = Math.max(0, Math.min(1,
                ((highest - lowest) / highest - MUTED_UP_TO) / (VIVID_FROM - MUTED_UP_TO)));
        float saturation = FRONT_SATURATION
                + (FRONT_VIVID_SATURATION - FRONT_SATURATION) * vivid;
        // Extra chroma restraint on warm orange skin blotches around mouth/stubble
        saturation *= 1f - 0.10f * warmSkin;
        saturation *= 1 - fade * (1 - vivid);
        float green = smooth(-0.06f, 0.04f, (rgb[1] - rgb[0]) / highest);
        float shadow = Math.max(0, 1 - luma / SHADOWS_BELOW);
        saturation *= 1 - (1 - SHADOW_SATURATION) * shadow * (0.5f + 0.5f * green);
        saturation *= 1 - (1 - HIGHLIGHT_SATURATION) * smooth(HIGHLIGHTS_FROM, 1, luma);
        for (int i = 0; i < 3; i++) rgb[i] = luma + saturation * (rgb[i] - luma);
    }

    // How much of a face lift applies at this brightness
    private static float liftWeight(float luma) {
        return smooth(LIFT_FROM, LIFT_FULL_FROM, luma)
                * (1 - smooth(LIFT_FADES_FROM, LIFT_ENDS_AT, luma));
    }

    // 0 up to the first value, 1 from the second, a smooth step between them
    private static float smooth(float from, float to, float value) {
        float t = Math.max(0, Math.min(1, (value - from) / (to - from)));
        return t * t * (3 - 2 * t);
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
