package com.vcam.engine;

import android.graphics.Bitmap;

import java.nio.ByteBuffer;

/**
 * Vcam Engine: image processing in Rust (rust/) behind a C++ JNI layer (src/main/cpp/), and
 * VCam Engine+ in C++ (src/main/cpp/plus/) behind the same layer.
 * Unlike PhotonCamera it needs no GPU, so it runs on any ABI the app ships for.
 */
public final class VcamEngine {
    private static Throwable loadError;
    private static boolean loaded;

    private VcamEngine() {}

    /** Loads the native library once. False if this device cannot load it. */
    public static synchronized boolean load() {
        if (!loaded && loadError == null) {
            try {
                System.loadLibrary("vcamengine");
                loaded = true;
            } catch (Throwable t) {
                loadError = t;
            }
        }
        return loaded;
    }

    /** Why {@link #load()} failed, or null. */
    public static synchronized Throwable loadError() {
        return loadError;
    }

    public static String version() {
        requireLoaded();
        return nativeVersion();
    }

    /**
     * Runs a synthetic burst through the pipeline and reports quality and speed. Takes about a
     * second: call it off the main thread.
     */
    public static String selfTest() {
        requireLoaded();
        return nativeSelfTest();
    }

    /** Night: lifted shadows, strong chroma smoothing. Otherwise a daylight photo look. */
    public static final int STYLE_PHOTO = 0;
    public static final int STYLE_NIGHT = 1;

    /** A RAW burst and how to develop it. Frames are from {@link #copyFrame}. */
    public static final class Burst {
        public long[] frames;
        public int width;
        public int height;
        /** SENSOR_INFO_COLOR_FILTER_ARRANGEMENT; Bayer only. */
        public int cfa;
        /** Black level of each 2x2 position, row by row. */
        public float[] black = new float[4];
        public float white;
        /** SENSOR_NOISE_PROFILE: variance = scale * signal + offset, signal in [0, 1]. */
        public float noiseScale;
        public float noiseOffset;
        /** {R/G, 1, B/G} of white under the scene's light, from the camera; null if unknown. */
        public float[] cameraNeutral;
        public boolean ownWhiteBalance;
        /** White balanced camera RGB to linear sRGB, row-major; null for none. */
        public float[] colorMatrix;
        /** Lens shading map gains, rows x columns x 4; null for none. */
        public float[] shading;
        public int shadingColumns;
        public int shadingRows;
        /** The full frame the shading map covers, and where the frames were cropped from it. */
        public int fullWidth;
        public int fullHeight;
        public int cropX;
        public int cropY;
        /** Clockwise degrees; the mirror is horizontal, after the rotation. */
        public int rotation;
        public boolean mirror;
        public int style = STYLE_PHOTO;
        /** Develop with VCam Engine+, the C++ engine with the frequency domain merge. */
        public boolean plus;
        /**
         * ARGB pixels of what the viewfinder showed, in any order; VCam Engine+ gives the photo
         * their brightness and colours. Null to leave them to the engine.
         */
        public int[] viewfinder;

        public int outputWidth() {
            return rotation % 180 == 90 ? height : width;
        }

        public int outputHeight() {
            return rotation % 180 == 90 ? width : height;
        }
    }

    /**
     * Copies the RAW_SENSOR samples of a width x height crop at (x, y) of [plane] to native
     * memory. Free the result with {@link #freeFrame}.
     */
    public static long copyFrame(ByteBuffer plane, int rowStride, int x, int y, int width,
            int height) {
        requireLoaded();
        return nativeCopyFrame(plane, rowStride, x, y, width, height);
    }

    public static void freeFrame(long frame) {
        if (frame != 0) nativeFreeFrame(frame);
    }

    /**
     * Merges and develops [burst] into [out], an ARGB_8888 bitmap of the output size. Takes
     * seconds: call it off the main thread. Returns a line about what was done. Frees the
     * burst's frames, whatever the outcome, as soon as they are merged.
     */
    public static String process(Burst burst, Bitmap out) {
        requireLoaded();
        int[] ints = {
                burst.width, burst.height, burst.cfa, burst.ownWhiteBalance ? 1 : 0,
                burst.shading != null ? burst.shadingColumns : 0,
                burst.shading != null ? burst.shadingRows : 0,
                burst.fullWidth, burst.fullHeight, burst.cropX, burst.cropY,
                burst.rotation, burst.mirror ? 1 : 0, burst.style, burst.plus ? 1 : 0,
        };
        float[] floats = new float[19];
        System.arraycopy(burst.black, 0, floats, 0, 4);
        floats[4] = burst.white;
        floats[5] = burst.noiseScale;
        floats[6] = burst.noiseOffset;
        if (burst.cameraNeutral != null) System.arraycopy(burst.cameraNeutral, 0, floats, 7, 3);
        if (burst.colorMatrix != null) System.arraycopy(burst.colorMatrix, 0, floats, 10, 9);
        return nativeProcess(burst.frames, ints, floats, burst.shading, burst.viewfinder, out);
    }

    private static void requireLoaded() {
        if (!load()) {
            throw new IllegalStateException("Vcam Engine native library is unavailable", loadError);
        }
    }

    private static native String nativeVersion();

    private static native String nativeSelfTest();

    private static native long nativeCopyFrame(ByteBuffer plane, int rowStride, int x, int y,
            int width, int height);

    private static native void nativeFreeFrame(long frame);

    private static native String nativeProcess(long[] frames, int[] ints, float[] floats,
            float[] shading, int[] viewfinder, Bitmap out);
}
