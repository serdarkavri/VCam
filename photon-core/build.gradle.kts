import java.io.File

plugins {
    alias(libs.plugins.android.library)
}

android {
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    // Photon's prebuilt libncnn.a / Halide archives were built against this NDK.
    ndkVersion = "27.0.12077973"
    namespace = "com.particlesdevs.photoncamera"

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DPHOTON_OPTIMIZE_POST_SPIRV=OFF",
                    "-DPHOTON_BUILD_MCRAW=ON",
                )
            }
        }
        // Photon reads these two from its own BuildConfig.
        buildConfigField("String", "VERSION_NAME", "\"photon-core\"")
        buildConfigField("int", "VERSION_CODE", "1")
    }

    buildFeatures {
        buildConfig = true
        dataBinding = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Photon's source tree is the git submodule at ../photon. Its own manifest
    // declares the Photon app, so this library uses a minimal manifest instead.
    sourceSets["main"].apply {
        manifest.srcFile("src/main/AndroidManifest.xml")
        java.srcDir("../photon/app/src/full/java")
        res.srcDir("../photon/app/src/main/res")
        assets.srcDir("../photon/app/src/main/assets")
        assets.srcDir("../photon/app/src/main/cpp/shaders/shared")
    }

    externalNativeBuild {
        cmake {
            path = file("../photon/app/src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    lint {
        abortOnError = false
    }
}

// A library's R ids are not compile-time constants, so Photon's `switch` over R.id does
// not compile here. Compile a copy of its Java sources that switches on each id's
// position instead; the submodule itself stays identical to the fork.
abstract class PatchPhotonSources : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val source: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun patch() {
        val target = output.get().asFile
        target.deleteRecursively()
        source.get().asFile.copyRecursively(target)

        switchOnIdPosition(target.resolve("com/particlesdevs/photoncamera/ui/camera/CameraUIController.java"))
        addLibraryStart(target.resolve("com/particlesdevs/photoncamera/app/PhotonCamera.java"))
        keepCaptureColors(target.resolve("com/particlesdevs/photoncamera/api/Camera2ApiAutoFix.java"))
        exposeRenderedPixels(target.resolve("com/particlesdevs/photoncamera/processing/encoder/NativeFrame.java"))
        hookBeforeEncode(target.resolve("com/particlesdevs/photoncamera/processing/processor/HdrxProcessor.java"))
        useCameraColour(target.resolve("com/particlesdevs/photoncamera/processing/render/Parameters.java"))
    }

    // VcamPlus develops with the white balance and colour matrix the camera reports for the
    // capture (Samsung's SW ISP pair when present) instead of the matrix Photon derives from the
    // static calibration (com.vcam.photon.SamsungColour)
    private fun useCameraColour(file: File) {
        var text = file.readText()
        val replacements = listOf(
            "Rational[] neutralR = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);" to
                "Rational[] neutralR = com.vcam.photon.SamsungColour.neutral(result);",
            "ColorSpaceTransform CST = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);" to
                "ColorSpaceTransform CST = com.vcam.photon.SamsungColour.transform(result);",
            "        if (wrongCalibration && !hasCustomMatrix) {" to
                "        if (com.vcam.photon.SamsungColour.active()) {\n" +
                "            wrongCalibration = true;\n" +
                "            hasCustomMatrix = false;\n" +
                "        }\n" +
                "        if (wrongCalibration && !hasCustomMatrix) {",
        )
        for ((old, new) in replacements) {
            check(text.split(old).size == 2) {
                "Parameters changed upstream; update PatchPhotonSources"
            }
            text = text.replace(old, new)
        }
        file.writeText(text)
    }

    // VcamPlus recolours the rendered photo in place before it is encoded (PhotonEngine.beforeEncode)
    private fun exposeRenderedPixels(file: File) {
        val text = file.readText()
        val marker = "    @Override public synchronized void close() {"
        check(text.split(marker).size == 2 && "private static native ByteBuffer pixels(" in text) {
            "NativeFrame changed upstream; update PatchPhotonSources"
        }
        file.writeText(
            text.replace(
                marker,
                "    /** The rendered RGBA_8888 pixels, row by row, without padding. */\n" +
                        "    public synchronized ByteBuffer basePixels() {\n" +
                        "        requireOpen();\n" +
                        "        return pixels(handle, false);\n" +
                        "    }\n\n" + marker,
            )
        )
    }

    private fun hookBeforeEncode(file: File) {
        var text = file.readText()
        val renderMarker = "            pipeline.runCapture(output, processingParameters, rendered);"
        val encodeMarker = "        StillEncoder.Result still = StillEncoder.encodeStill("
        check(text.split(renderMarker).size == 2 && text.split(encodeMarker).size == 2) {
            "HdrxProcessor changed upstream; update PatchPhotonSources"
        }
        text = text.replace(
            renderMarker,
            "            if (com.vcam.photon.PhotonEngine.renderWithRust(" +
                "output, processingParameters, imageFile, exifData, processingEventsListener, callback)) {\n" +
                "                return;\n" +
                "            }\n$renderMarker"
        )
        text = text.replace(encodeMarker, "        com.vcam.photon.PhotonEngine.beforeEncode(rendered);\n$encodeMarker")
        file.writeText(text)
    }

    // ApplyRes overwrites the result's colour values with the ones Photon's own preview last
    // reported. Under Vcam there is no CaptureController, and the result of the still capture
    // already carries them.
    private fun keepCaptureColors(file: File) {
        val text = file.readText()
        val calls = Regex("""fix\.whitePoint\(\);\s*fix\.CCM\(\);""")
        check(calls.findAll(text).count() == 1) {
            "Camera2ApiAutoFix changed upstream; update PatchPhotonSources"
        }
        file.writeText(
            calls.replace(
                text,
                "if (PhotonCamera.getCaptureController() != null) { fix.whitePoint(); fix.CCM(); }",
            )
        )
    }

    private fun switchOnIdPosition(file: File) {
        val text = file.readText()
        val header = "switch (view.getId()) {"
        val label = Regex("""case (R\.id\.\w+):""")
        val ids = label.findAll(text).map { it.groupValues[1] }.toList()
        check(ids.isNotEmpty() && text.split(header).size == 2) {
            "CameraUIController changed upstream; update PatchPhotonSources"
        }
        var position = 0
        file.writeText(
            label.replace(text) { "case ${position++}:" }.replace(
                header,
                "switch (java.util.Arrays.asList(${ids.joinToString()}).indexOf(view.getId())) {",
            )
        )
    }

    // Photon sets itself up as the Application. Vcam has its own, so add a way to start the
    // parts the processing pipeline reads, without Photon's UI, crash handler or launcher icons.
    private fun addLibraryStart(file: File) {
        val text = file.readText()
        val marker = "    private void initModules() {"
        val required = listOf(
            marker, "prepareVulkanPipelines(", "vulkanPipelinesReady", "mSupportedDevice = new SupportedDevice(",
            "mSettings = new Settings();", "mPreviewParameters", "mAssetLoader",
        )
        // Photon's switches save themselves through getInstance, which otherwise only knows an
        // Activity of Photon's own application.
        val lookup = "    public static PhotonCamera getInstance(Context context) {\n"
        check(required.all { it in text } && lookup in text) {
            "PhotonCamera changed upstream; update PatchPhotonSources"
        }
        val found = "        if (!(context instanceof Activity) && sPhotonCamera != null) return sPhotonCamera;\n"
        file.writeText(
            text.replace(lookup, lookup + found).replace(marker, LIBRARY_START + marker)
        )
    }

    private companion object {
        const val LIBRARY_START = """
    public static synchronized void attachAsLibrary(Context context) {
        if (sPhotonCamera != null) return;
        PhotonCamera engine = new PhotonCamera();
        sPhotonCamera = engine;
        try {
            engine.startAsLibrary(context.getApplicationContext());
        } catch (RuntimeException | Error e) {
            sPhotonCamera = null;
            throw e;
        }
    }

    private void startAsLibrary(Context base) {
        super.attachBaseContext(base);
        SimpleStorageHelper.init(this);
        executorService.execute(() -> {
            boolean ready = false;
            try {
                System.loadLibrary("ncnnMl");
                prepareVulkanPipelines(getCacheDir().getAbsolutePath());
                ready = true;
            } catch (RuntimeException | LinkageError e) {
                android.util.Log.w("PhotonCamera", "Vulkan pipeline warm-up unavailable", e);
            } finally {
                vulkanPipelinesReady.complete(ready);
            }
        });
        SensorManager sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        mGravity = new Gravity(sensorManager);
        mGyro = new Gyro(sensorManager);
        mSettingsManager = new SettingsManager(this);
        mSupportedDevice = new SupportedDevice(mSettingsManager, this);
        MigrationManager.migrate(mSettingsManager);
        PreferenceKeys.initialise(mSettingsManager);
        mSettings = new Settings();
        mPreviewParameters = new PreviewParameters();
        mAssetLoader = new AssetLoader(this);
        // Photon writes the preference defaults from its camera screen. Without them sliders
        // and lists read as 0: grey photos, an RGGB sensor layout forced and no denoising.
        androidx.preference.PreferenceManager.setDefaultValues(
                this, com.particlesdevs.photoncamera.R.xml.preferences, true);
        PreferenceKeys.setDefaults(this);
        mSettings.loadCache();
        mSupportedDevice.loadCheck();
        // Vcam adds no watermark to photos.
        mSettingsManager.set(SettingsManager.SCOPE_GLOBAL, PreferenceKeys.Key.KEY_SHOW_WATERMARK, false);
    }

"""
    }
}

androidComponents {
    onVariants { variant ->
        val name = "patch${variant.name.replaceFirstChar { it.uppercase() }}PhotonSources"
        val patch = tasks.register<PatchPhotonSources>(name) {
            source.set(layout.projectDirectory.dir("../photon/app/src/main/java"))
        }
        variant.sources.java?.addGeneratedSourceDirectory(patch, PatchPhotonSources::output)
    }
}

dependencies {
    implementation(project(":photon-circularbar"))
    implementation(project(":vcam-render"))
    implementation("de.hdodenhof:circleimageview:3.1.0")
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("org.jetbrains:annotations:26.1.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("com.github.bumptech.glide:glide:5.0.5")
    annotationProcessor("com.github.bumptech.glide:compiler:5.0.5")
    implementation("commons-io:commons-io:20030203.000550")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("androidx.navigation:navigation-fragment-ktx:2.9.7")
    implementation("androidx.navigation:navigation-ui-ktx:2.9.7")
    implementation("com.davemorrissey.labs:subsampling-scale-image-view-androidx:3.10.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation(libs.material)
    implementation("androidx.graphics:graphics-shapes:1.0.1")
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")
    implementation(libs.androidx.core.ktx)
    implementation("com.anggrayudi:storage:2.2.0")
    implementation("me.zhanghai.android.libarchive:library:1.1.6")
}
