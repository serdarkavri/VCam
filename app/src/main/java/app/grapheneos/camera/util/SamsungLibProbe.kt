package app.grapheneos.camera.util

import app.grapheneos.camera.capturer.VStackNative

/**
 * Feasibility probe for Samsung's on-device camera processing libraries (ROADMAP 13.1): can
 * Vcam load them and build their engines? Samsung Camera runs its multi-frame merge, AI ISP,
 * local tone mapping and super resolution through these. AndroidManifest.xml requests them
 * with `<uses-native-library android:required="false">`; on other phones they are missing.
 *
 * Each library is loaded, its version read and one engine object built with the library's
 * factory, then freed. Nothing is processed. Native code: app/src/main/cpp/samsung_probe.cpp,
 * log tag `SamsungProbe`.
 */
object SamsungLibProbe {

    private class Lib(val name: String, val factory: String, val destroy: String?)

    // Every factory takes no argument (read from the S25 Ultra's libraries). A __*_Create
    // factory has no exported free function, so its small object stays allocated.
    private val LIBS = listOf(
        // /system/lib64, public.libraries-camera.samsung.txt
        Lib("libLocalTM_pcc.camera.samsung.so",
            "secLocalTMWrapper_initialize", "secLocalTMWrapper_destroy"),
        Lib("libMultiFrameProcessing30.camera.samsung.so",
            "MultiFrameProcessing30_initialize", "MultiFrameProcessing30_destroy"),
        Lib("libSwIsp_wrapper_v1.camera.samsung.so",
            "dlispWrapper_initialize", "dlispWrapper_destroy"),
        Lib("libhybridHDR_wrapper.camera.samsung.so", "__ArcHDRIF_Create", null),
        Lib("libAEBHDR_wrapper.camera.samsung.so", "__ArcHDRIF_Create", null),
        // /vendor/lib64, vendor public.libraries.txt
        Lib("libLocalTM_wrapper.camera.samsung.so",
            "secLocalTMWrapper_initialize", "secLocalTMWrapper_destroy"),
        Lib("libBayerAIPhoto.camera.samsung.so",
            "BayerAIPhotoInterface_initialize", "BayerAIPhotoInterface_destroy"),
        Lib("libbayeraiphoto_wrapper_v1.camera.samsung.so", "__BayerAIPhotoIF_Create", null),
        Lib("libFusionAIPhoto.camera.samsung.so",
            "FusionAIPhotoInterface_initialize", "FusionAIPhotoInterface_destroy"),
        Lib("libFusionAIPhoto_wrapper.camera.samsung.so",
            "AiModePhotoWrapper_initialize", "AiModePhotoWrapper_destroy"),
        Lib("libBayerSR10.camera.samsung.so",
            "BayerSRInterface_initialize", "BayerSRInterface_destroy"),
        Lib("libTetraSR10.camera.samsung.so",
            "TetraSRInterface_initialize", "TetraSRInterface_destroy"),
        Lib("libsecsuperresolution_wrapper_v1.camera.samsung.so", "__SecSRIF_Create", null),
    )

    /** Runs the probe on the calling thread and returns one line per library. */
    fun run(): String {
        if (!VStackNative.isLoaded) return "libvcamstack is missing"
        return LIBS.joinToString("\n\n") { probe(it.name, it.factory, it.destroy) }
    }

    @JvmStatic
    private external fun probe(lib: String, factory: String, destroy: String?): String
}
