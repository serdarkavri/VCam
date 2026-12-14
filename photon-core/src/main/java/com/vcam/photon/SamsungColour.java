package com.vcam.photon;

import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.RggbChannelVector;
import android.util.Log;
import android.util.Rational;

/**
 * Develops a VcamPlus burst with the colour the camera itself uses. Every capture result carries
 * the white balance gains and the sensor-to-sRGB matrix of the camera's processing; Samsung's HAL
 * adds a second pair, the one its RAW ("SW ISP") processing develops with. Photon instead builds
 * its matrix from the static calibration, interpolated by colour temperature, which on the Galaxy
 * S25 Ultra leaves neutrals yellow-green and skin orange.
 *
 * <p>Order of preference: Samsung's SW ISP gains and matrix together, then the standard neutral
 * point and COLOR_CORRECTION_TRANSFORM, each from the burst's result before the warm-up frame's,
 * then Photon's own calculation. The Galaxy S25 Ultra sends Vcam no SW ISP matrix, and the
 * standard one only for frames it develops itself (not RAW-only ones). Photon's
 * Parameters.ReCalcColor calls in here (patched in by PatchPhotonSources). The tag names and types
 * are the HAL's; no Samsung code is used.
 */
public final class SamsungColour {
    private static final String TAG = "SamsungColour";

    private static final CaptureResult.Key<RggbChannelVector> SW_ISP_GAINS =
            new CaptureResult.Key<>("samsung.android.colorCorrection.gainsSwIsp",
                    RggbChannelVector.class);
    private static final CaptureResult.Key<ColorSpaceTransform> SW_ISP_TRANSFORM =
            new CaptureResult.Key<>("samsung.android.colorCorrection.transformSwIsp",
                    ColorSpaceTransform.class);
    // Precision of the neutral point handed to Photon
    private static final int NEUTRAL_DENOMINATOR = 1 << 20;

    // The neutral point and matrix the photo being processed develops with, or null for Photon's
    // own. Chosen by begin(); PROCESSING_LOCK only.
    private static Rational[] neutralOfShot;
    private static ColorSpaceTransform matrixOfShot;
    // Which colour the photo being processed was developed with, or null when not enabled
    private static volatile String source;

    private SamsungColour() {
    }

    /**
     * Called by PhotonEngine before each photo: picks the camera colour [burst] develops with.
     * The HAL reports identity for the matrix of RAW-only frames, so [developed], a frame the camera
     * developed itself just before the burst (white balance locked since), stands in for it. Either
     * may be null.
     */
    static void begin(boolean on, CaptureResult burst, CaptureResult developed) {
        neutralOfShot = null;
        matrixOfShot = null;
        source = null;
        if (!on) return;
        CaptureResult[] results = {burst, developed};
        String[] names = {"", ", warm-up frame"};
        for (int i = 0; i < results.length && matrixOfShot == null; i++) {
            CaptureResult result = results[i];
            if (result == null) continue;
            RggbChannelVector gains = swIspGains(result);
            ColorSpaceTransform transform = swIspTransform(result);
            if (gains == null || transform == null) continue;
            float green = (gains.getGreenEven() + gains.getGreenOdd()) / 2;
            neutralOfShot = new Rational[]{
                    fraction(green / gains.getRed()),
                    fraction(1),
                    fraction(green / gains.getBlue()),
            };
            matrixOfShot = transform;
            source = "Samsung SW ISP" + names[i];
        }
        for (int i = 0; i < results.length && matrixOfShot == null; i++) {
            CaptureResult result = results[i];
            if (result == null) continue;
            ColorSpaceTransform transform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
            if (!usable(transform)) continue;
            // The white balance that goes with this matrix
            Rational[] neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
            neutralOfShot = neutral != null ? neutral
                    : burst != null ? burst.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT) : null;
            matrixOfShot = transform;
            source = "camera" + names[i];
        }
        if (matrixOfShot == null) source = "Photon calculated";
        Log.i(TAG, source + ": neutral " + java.util.Arrays.toString(neutralOfShot)
                + ", matrix " + matrixOfShot);
    }

    /** Clears per-shot matrices after processing finishes; [source] stays readable for EXIF. */
    static void end() {
        neutralOfShot = null;
        matrixOfShot = null;
    }

    /** Which colour the last photo was developed with, or null when it was Photon's as usual. */
    static String source() {
        return source;
    }

    /** Whether [result] carries a colour matrix the camera developed a frame with. */
    public static boolean hasColour(CaptureResult result) {
        return result != null && (usable(result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM))
                || swIspGains(result) != null && swIspTransform(result) != null);
    }

    /** The neutral point Photon develops with: the camera's chosen by begin(), else the result's. */
    public static Rational[] neutral(CaptureResult result) {
        return neutralOfShot != null ? neutralOfShot
                : result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
    }

    /** The matrix Photon develops with: the camera's chosen by begin(), else the result's. */
    public static ColorSpaceTransform transform(CaptureResult result) {
        return matrixOfShot != null ? matrixOfShot
                : result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
    }

    /** Whether ReCalcColor should develop with the matrix [transform] returned. */
    public static boolean active() {
        return matrixOfShot != null;
    }

    private static RggbChannelVector swIspGains(CaptureResult result) {
        RggbChannelVector gains = vendor(result, SW_ISP_GAINS);
        if (gains == null) return null;
        float[] values = {gains.getRed(), gains.getGreenEven(), gains.getGreenOdd(), gains.getBlue()};
        for (float v : values) {
            if (!(v > 0) || Float.isInfinite(v)) return null;
        }
        return gains;
    }

    private static ColorSpaceTransform swIspTransform(CaptureResult result) {
        ColorSpaceTransform transform = vendor(result, SW_ISP_TRANSFORM);
        return usable(transform) ? transform : null;
    }

    // A vendor key the result may not carry, or this device may not define
    private static <T> T vendor(CaptureResult result, CaptureResult.Key<T> key) {
        try {
            return result.get(key);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // A matrix with colour in it: every row sums to about 1 and some entry is off the diagonal
    private static boolean usable(ColorSpaceTransform transform) {
        if (transform == null) return false;
        boolean offDiagonal = false;
        for (int row = 0; row < 3; row++) {
            double sum = 0;
            for (int column = 0; column < 3; column++) {
                double v = transform.getElement(column, row).doubleValue();
                if (Double.isNaN(v) || Double.isInfinite(v)) return false;
                sum += v;
                if (row != column && v != 0) offDiagonal = true;
            }
            if (Math.abs(sum - 1) > 0.25) return false;
        }
        return offDiagonal;
    }

    private static Rational fraction(double value) {
        return new Rational((int) Math.round(value * NEUTRAL_DENOMINATOR), NEUTRAL_DENOMINATOR);
    }
}
