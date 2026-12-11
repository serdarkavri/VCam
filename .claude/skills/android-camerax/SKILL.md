---
name: android-camerax
description: Production-grade engineering guide for Android Jetpack CameraX (1.7.0+ CameraPipe architecture). Use when implementing or debugging camera preview (Compose CameraXViewfinder or XML PreviewView), photo capture (JPEG, RAW/DNG, Ultra HDR), video recording (Recorder + Media3 Muxer, 10-bit HDR, high-speed), real-time frame processing (CPU/GPU ImageAnalysis, ML Kit, Media3 Effects), vendor extensions (Bokeh, Night, HDR), SessionConfig, Feature Groups, concurrent cameras, or Camera2Interop V2.
license: Apache-2.0
compatibility: Android minSdk 23+ (minSdk 24+ recommended for latest AndroidX transitive dependencies), Java 11+, Kotlin Coroutines, Jetpack Compose or Android Views.
metadata:
  library-group: androidx.camera
  target-version: 1.7.0
  backend-engine: CameraPipe
  languages: Kotlin / Java
---

# Android Jetpack CameraX Engineering Skill

You are building and maintaining Android camera features using **Jetpack CameraX (`androidx.camera:*` v1.7.0+)**. CameraX runs on the **CameraPipe** backend and uses **Media3 Muxer** by default for video capture.

Always enforce modern 1.6/1.7+ APIs and strictly reject deprecated legacy patterns from CameraX 1.0–1.4.

---

## 1. Gradle Dependencies (`libs.versions.toml`)

Keep core CameraX artifacts strictly aligned on the **same version** (`1.7.0`):

```toml
[versions]
camerax = "1.7.0"

[libraries]
camerax-core = { group = "androidx.camera", name = "camera-core", version.ref = "camerax" }
camerax-camera2 = { group = "androidx.camera", name = "camera-camera2", version.ref = "camerax" } # Includes CameraPipe backend
camerax-lifecycle = { group = "androidx.camera", name = "camera-lifecycle", version.ref = "camerax" }
camerax-video = { group = "androidx.camera", name = "camera-video", version.ref = "camerax" }
camerax-compose = { group = "androidx.camera", name = "camera-compose", version.ref = "camerax" } # Native Compose viewfinder
camerax-view = { group = "androidx.camera", name = "camera-view", version.ref = "camerax" } # Legacy XML PreviewView / LifecycleCameraController
camerax-extensions = { group = "androidx.camera", name = "camera-extensions", version.ref = "camerax" }
camerax-mlkit = { group = "androidx.camera", name = "camera-mlkit-vision", version.ref = "camerax" }
camerax-effects = { group = "androidx.camera", name = "camera-effects", version.ref = "camerax" }
camerax-feature-query = { group = "androidx.camera", name = "camera-feature-combination-query", version.ref = "camerax" }
```

Ensure `compileOptions` and `kotlinOptions` target **Java 11** or higher (`JavaVersion.VERSION_11`).

---

## 2. Architectural Decision Rules

1. **Compose-First UI (`CameraXViewfinder`):**
   - In Jetpack Compose projects, **never** wrap `PreviewView` inside `AndroidView`.
   - Always use `CameraXViewfinder` from `androidx.camera:camera-compose`. Leverage 1.7+ built-in pinch-to-zoom, tap-to-focus gestures, stream state observation, and screen flash support, or use `MutableCoordinateTransformer` for custom overlays (bounding boxes, focus rings).
2. **`ProcessCameraProvider` + `SessionConfig` over `CameraController`:**
   - Use `LifecycleCameraController` **only** for trivial, single-screen XML prototypes.
   - For production apps, MVVM/MVI architectures, Compose UIs, or multi-use-case pipelines, use `ProcessCameraProvider.awaitInstance(context)` (Kotlin suspending API) combined with **`SessionConfig`** (or `ExtensionSessionConfig` when using OEM Extensions) to atomically declare use cases, `ViewPort`, `CameraEffect`s, and **Feature Groups**.
3. **`ResolutionSelector` Only (No Deprecated Target Size/Aspect APIs):**
   - Never call deprecated `setTargetAspectRatio()` or `setTargetResolution()`.
   - Always build a `ResolutionSelector` with `AspectRatioStrategy`, `ResolutionStrategy`, and `ResolutionFilter` when specific sensor sizes are required.
4. **Feature Group API for Hardware Capabilities:**
   - Instead of guessing whether a device supports simultaneous **10-bit HDR + 60 FPS + Preview Stabilization + Ultra HDR**, group required and preferred features via the **SessionConfig / Feature Group API** (and pre-query with `camera-feature-combination-query` if building capability toggles in UI).
5. **Camera2Interop V2 (Stable in 1.7.0):**
   - Do **not** use the deprecated V1 `Camera2Interop.Extender` or old `Camera2CameraInfo` classes (`@ExperimentalCamera2Interop`).
   - Use the stabilized, type-safe **Camera2Interop V2** APIs and Kotlin DSL builders when reading `CameraCharacteristics`, binding specific physical lens IDs, or injecting low-level `CaptureRequest` keys.

---

## 3. Core Implementation Patterns

### A. Compose-Native Preview & Lifecycle Binding (Kotlin Coroutines)

Keep `SurfaceRequest` state in a `ViewModel` and bind to the UI `LifecycleOwner`:

```kotlin
class CameraViewModel : ViewModel() {
    private val _surfaceRequest = MutableStateFlow<SurfaceRequest?>(null)
    val surfaceRequest: StateFlow<SurfaceRequest?> = _surfaceRequest.asStateFlow()

    val previewUseCase = Preview.Builder().build().apply {
        setSurfaceProvider { request -> _surfaceRequest.value = request }
    }

    val imageCaptureUseCase = ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        .build()

    suspend fun bindCamera(appContext: Context, lifecycleOwner: LifecycleOwner) {
        val provider = ProcessCameraProvider.awaitInstance(appContext)
        val sessionConfig = SessionConfig(
            useCases = listOf(previewUseCase, imageCaptureUseCase)
        )
        provider.unbindAll()
        provider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_BACK_CAMERA,
            sessionConfig
        )
    }
}

@Composable
fun CameraScreen(viewModel: CameraViewModel) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val surfaceRequest by viewModel.surfaceRequest.collectAsStateWithLifecycle()

    LaunchedEffect(lifecycleOwner) {
        viewModel.bindCamera(context.applicationContext, lifecycleOwner)
    }

    surfaceRequest?.let { request ->
        CameraXViewfinder(
            surfaceRequest = request,
            modifier = Modifier.fillMaxSize()
        )
    }
}
```

### B. Still Photo Capture (JPEG, Ultra HDR, RAW/DNG)
- **Ultra HDR (`JPEG_R`):** Query `ImageCapture.getImageCaptureCapabilities(camera.cameraInfo)` for `OUTPUT_FORMAT_JPEG_ULTRA_HDR` before setting `.setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)`.
- **RAW / DNG Capture:** Verify `OUTPUT_FORMAT_RAW` or `OUTPUT_FORMAT_RAW_JPEG` capability via `ImageCaptureCapabilities` before enabling simultaneous DNG + JPEG output.
- **Zero-Shutter-Lag (ZSL):** Use `CAPTURE_MODE_ZERO_SHUTTER_LAG` only after checking `cameraInfo.isZslSupported`; note that ZSL is mutually exclusive with OEM Extensions and VideoCapture on many HALs.
- **Front-Camera Screen Flash:** In Compose, bind `ImageCapture.ScreenFlash` via `CameraXViewfinder` screen flash state rather than manually mutating window brightness without lifecycle cleanup.

### C. Video Capture (`Recorder` + `VideoCapture`)
- Build a `Recorder` with `QualitySelector.fromOrderedList(listOf(Quality.QHD, Quality.UHD, Quality.FHD, Quality.HD), FallbackStrategy.higherQualityOrLowerThan(Quality.FHD))`.
- For **10-bit HDR video**, configure `.setDynamicRange(DynamicRange.HDR_UNSPECIFIED_10_BIT)` on both `Preview` and `VideoCapture` (or declare via Feature Groups so preview and recording share a compatible HDR stream).
- Manage active `Recording` instances cleanly: handle `VideoRecordEvent.Start`, `Pause`, `Resume`, and `Finalize` (always checking `event.hasError()`), and only add `.withAudioEnabled()` after verifying runtime `Manifest.permission.RECORD_AUDIO`.

### D. Real-Time `ImageAnalysis` (CPU & GPU Pipelines)
- **Strict Proxy Closing:** Every `ImageProxy` delivered to `ImageAnalysis.Analyzer.analyze(imageProxy)` **must** call `imageProxy.close()` in a `try / finally` block (or inside the async completion callback of ML Kit Tasks). Failing to close a single frame stalls the entire pipeline under `STRATEGY_KEEP_ONLY_LATEST`.
- **Coordinate Mapping:** Always honor `imageProxy.imageInfo.rotationDegrees` and `imageProxy.cropRect`. When drawing ML detections onto `CameraXViewfinder`, transform sensor coordinates to UI coordinates via `MutableCoordinateTransformer`.
- **Format & GPU Path:** Prefer `OUTPUT_IMAGE_FORMAT_YUV_420_888` for ML Kit / OpenCV, `OUTPUT_IMAGE_FORMAT_RGBA_8888` (or 1.7+ GPU `ImageAnalysis` output) when feeding OpenGL/Vulkan shaders or TFLite GPU delegates directly.

### E. Vendor Extensions (Bokeh, Night, HDR, Face Retouch)
- Obtain `ExtensionsManager` via suspending `ExtensionsManager.getInstanceAsync(context, cameraProvider).await()` (or 1.6+ suspending helper).
- Always check `extensionsManager.isExtensionAvailable(cameraSelector, ExtensionMode.NIGHT)` before obtaining the extension-enabled `CameraSelector` or configuring `ExtensionSessionConfig`.
- Observe Night Mode indicators and postview/process progress callbacks (`OnImageCapturedCallback.onCaptureProcessProgressed` and `onPostviewBitmapAvailable`) to keep the UI responsive during multi-frame OEM computational captures.

---

## 4. Hardware Stream Limits & Strict Guardrails

1. **Stream Combination Budgets:** Many Android Camera2 HALs (`LIMITED` / `FULL`) cannot bind `Preview` + `VideoCapture` + `ImageCapture` + `ImageAnalysis` (4 streams) simultaneously without dropping to fallback resolutions or throwing `IllegalArgumentException`. Always test 3+ use case combinations with `cameraInfo.isSessionConfigSupported(sessionConfig)` before binding, and degrade gracefully (e.g., drop `ImageAnalysis` during 4K/60fps recording).
