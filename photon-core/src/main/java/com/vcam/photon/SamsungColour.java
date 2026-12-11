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
 * <p>Order of preference: Samsung's SW ISP gains and matrix together, then the result's standard
 * neutral point and COLOR_CORRECTION_TRANSFORM, then Photon's own calculation. Photon's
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

    // Whether the photo being processed takes the camera's colour. PROCESSING_LOCK only.
    private static boolean enabled;
    // Whether ReCalcColor got a camera matrix for the photo being processed
    private static boolean matrixFromCamera;
    // Which colour the photo being processed was developed with, or null when not enabled
    private static volatile String source;

    private SamsungColour() {
    }

    /** Called by PhotonEngine before each photo. */
    static void begin(boolean on) {
        enabled = on;
        matrixFromCamera = false;
        source = on ? "Photon calculated" : null;
    }

    /** Which colour the last photo was developed with, or null when it was Photon's as usual. */
    static String source() {
        return source;
    }

    /** The neutral point Photon develops with: from the SW ISP gains when it takes them. */
    public static Rational[] neutral(CaptureResult result) {
        Rational[] standard = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
        if (!enabled) return standard;
        RggbChannelVector gains = swIspGains(result);
        if (gains == null || swIspTransform(result) == null) return standard;
        float green = (gains.getGreenEven() + gains.getGreenOdd()) / 2;
        return new Rational[]{
                fraction(green / gains.getRed()),
                fraction(1),
                fraction(green / gains.getBlue()),
        };
    }

    /** The matrix Photon develops with: the SW ISP one, else the result's standard one. */
    public static ColorSpaceTransform transform(CaptureResult result) {
        ColorSpaceTransform standard = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        if (!enabled) return standard;
        ColorSpaceTransform swIsp = swIspGains(result) != null ? swIspTransform(result) : null;
        ColorSpaceTransform chosen = swIsp != null ? swIsp : usable(standard) ? standard : null;
        matrixFromCamera = chosen != null;
        source = swIsp != null ? "Samsung SW ISP" : chosen != null ? "camera" : "Photon calculated";
        Log.i(TAG, source + ": neutral " + java.util.Arrays.toString(neutral(result))
                + ", matrix " + chosen);
        return chosen != null ? chosen : standard;
    }

    /** Whether ReCalcColor should develop with the matrix [transform] returned. */
    public static boolean active() {
        return enabled && matrixFromCamera;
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
