package com.vcam.render;

import java.nio.ByteBuffer;

/**
 * Minimal 16-bit FP16 Bayer RAW -> RGBA_8888 renderer implemented in Rust.
 * Bypasses heavy multi-scale HDR / shadow-lifting pipelines to preserve natural viewfinder light.
 */
public final class RustRenderer {
    private static volatile boolean loaded;
    private static volatile boolean loadFailed;

    private RustRenderer() {}

    public static boolean isAvailable() {
        ensureLoaded();
        return loaded;
    }

    public static String version() {
        ensureLoaded();
        if (!loaded) return "unavailable";
        return nativeVersion();
    }

    /**
     * Renders a normalized IEEE-754 FP16 Bayer RAW direct buffer into a rotated/mirrored
     * RGBA_8888 direct buffer.
     *
     * @return 0 on success, negative error code otherwise
     */
    public static int renderFp16Bayer(
            ByteBuffer rawF16,
            int width,
            int height,
            int cfa,
            int rotation,
            boolean mirror,
            float[] whitePoint,
            float[] gainMap,
            int mapW,
            int mapH,
            float[] sensorToProPhoto,
            float[] displayMatrix,
            ByteBuffer outRgba) {
        ensureLoaded();
        if (!loaded) return -100;
        return nativeRenderFp16Bayer(
                rawF16, width, height, cfa, rotation, mirror,
                whitePoint, gainMap, mapW, mapH,
                sensorToProPhoto, displayMatrix, outRgba);
    }

    /**
     * Renders a normalized IEEE-754 FP16 Bayer RAW direct buffer into a rotated/mirrored
     * RGBA_8888 direct buffer, optionally guided by a downsampled viewfinder RGBA reference.
     *
     * @param outReport optional 1-element array receiving the alignment/tone report
     * @return 0 on success, negative error code otherwise
     */
    public static int renderFp16BayerWithViewfinder(
            ByteBuffer rawF16,
            int width,
            int height,
            int cfa,
            int rotation,
            boolean mirror,
            float[] whitePoint,
            float[] gainMap,
            int mapW,
            int mapH,
            float[] sensorToProPhoto,
            float[] displayMatrix,
            byte[] vfRgba,
            int vfWidth,
            int vfHeight,
            boolean vfMatchTone,
            ByteBuffer outRgba,
            String[] outReport) {
        ensureLoaded();
        if (!loaded) return -100;
        return nativeRenderFp16BayerWithViewfinder(
                rawF16, width, height, cfa, rotation, mirror,
                whitePoint, gainMap, mapW, mapH,
                sensorToProPhoto, displayMatrix,
                vfRgba, vfWidth, vfHeight, vfMatchTone,
                outRgba, outReport);
    }

    private static void ensureLoaded() {
        if (loaded || loadFailed) return;
        synchronized (RustRenderer.class) {
            if (loaded || loadFailed) return;
            try {
                System.loadLibrary("vcamrender");
                loaded = true;
            } catch (UnsatisfiedLinkError e) {
                loadFailed = true;
            }
        }
    }

    private static native String nativeVersion();

    private static native int nativeRenderFp16Bayer(
            ByteBuffer rawF16,
            int width,
            int height,
            int cfa,
            int rotation,
            boolean mirror,
            float[] whitePoint,
            float[] gainMap,
            int mapW,
            int mapH,
            float[] sensorToProPhoto,
            float[] displayMatrix,
            ByteBuffer outRgba);

    private static native int nativeRenderFp16BayerWithViewfinder(
            ByteBuffer rawF16,
            int width,
            int height,
            int cfa,
            int rotation,
            boolean mirror,
            float[] whitePoint,
            float[] gainMap,
            int mapW,
            int mapH,
            float[] sensorToProPhoto,
            float[] displayMatrix,
            byte[] vfRgba,
            int vfWidth,
            int vfHeight,
            boolean vfMatchTone,
            ByteBuffer outRgba,
            String[] outReport);
}
