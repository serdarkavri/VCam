package com.vcam.engine;

/**
 * Vcam Engine: image processing in Rust (rust/) behind a C++ JNI layer (src/main/cpp/).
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

    private static void requireLoaded() {
        if (!load()) {
            throw new IllegalStateException("Vcam Engine native library is unavailable", loadError);
        }
    }

    private static native String nativeVersion();

    private static native String nativeSelfTest();
}
