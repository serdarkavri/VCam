---
name: photoncamera-dev
description: Technical guide and operational workflow for building, modifying, debugging, and extending PhotonCamera (com.particlesdevs.photoncamera) — an Android Camera2 computational photography app featuring multi-frame RAW burst stacking (HDRX), OpenGL ES / GLSL shader pipelines, and per-sensor hardware tuning. Use when working on Camera2 RAW capture, HdrxProcessor, PostPipeline nodes, GLSL shaders, sensor calibration, or Android UI/Gradle tasks in this repository.
license: GPL-3.0-or-later
compatibility: Requires JDK 17+, Android SDK/NDK, Gradle Wrapper (./gradlew), and an ARM64 Android device supporting Camera2 RAW_SENSOR (LEVEL_3 or FULL) and OpenGL ES 3.1+.
metadata:
  project: serdarkavri/PhotonCamera (fork of eszdman/PhotonCamera)
  package: com.particlesdevs.photoncamera
  default-branch: dev
  primary-language: Java / GLSL
---

# PhotonCamera Engineering Skill

You are working on **PhotonCamera** (`com.particlesdevs.photoncamera`), a computational photography Android application licensed under **GNU GPLv3**. Unlike standard camera apps, PhotonCamera bypasses OEM JPEG pipelines by capturing bursts of underexposed `RAW_SENSOR` frames via Android's Camera2 API and processing them through a custom GPU-accelerated **OpenGL ES / GLSL** node graph (**HDRX**).

Follow the architectural boundaries, memory constraints, and shader conventions documented below whenever making changes.

---

## 1. Repository Layout & Architecture Map

All primary Java sources reside under `app/src/main/java/com/particlesdevs/photoncamera/`, and GLSL compute/fragment shaders reside under `app/src/main/assets/shaders/`.

| Subsystem | Primary Paths / Classes | Responsibility |
| :--- | :--- | :--- |
| **Camera2 & Burst Capture** | `capture/CaptureController.java` | Camera2 session lifecycle, `RAW_SENSOR` / YUV `ImageReader` management, continuous burst acquisition, manual focus/ISO/shutter control. |
| **Exposure & Frame Planning** | `processing/parameters/IsoExpoSelector.java`, `ExposureIndex.java`, `FrameNumberSelector.java` | Dynamic frame count calculation, underexposure bracketing, and ISO/shutter speed splitting prior to burst capture. |
| **Motion & Gyro Tracking** | `control/Gyro.java`, `control/GyroBurst.java` | Hardware gyroscope sampling synchronized with burst timestamps for motion blur rejection and coarse alignment. |
| **Frame Ownership & I/O** | `processing/ImageFrame.java`, `ImageSaver.java`, `ImageSaverSelector.java` | `ByteBuffer` ownership of RAW frames, DNG/JPEG encoding, EXIF/XMP writing, and MediaStore persistence. |
| **Processing Orchestrators** | `processing/processor/HdrxProcessor.java`, `UnlimitedProcessor.java` | Top-level computational photography orchestrators bridging `ImageFrame` bursts into the OpenGL alignment/merge stage and `PostPipeline`. |
| **Sensor & Color Metadata** | `processing/render/Parameters.java`, `NoiseModeler.java`, `ColorCorrectionTransform.java`, `Converter.java` | CFA Bayer pattern metadata, dynamic black/white levels, lens shading maps, shot/read noise modeling, and CIE XYZ to sRGB/P3 CCM interpolation. |
| **OpenGL Core Engine** | `processing/opengl/GLBasePipeline.java`, `GLProg.java`, `GLTexture.java`, `GLUtils.java` | Headless EGL context management, FBO ping-ponging, texture allocation (`FP16` / `UI16`), and GLSL shader compilation/uniform binding. |
| **Alignment & Temporal Merge** | `processing/opengl/scripts/PyramidAlignment.java`, `FlowNetAlignment.java`, `PyramidMerging.java`, `AverageRaw.java` + `assets/shaders/alignment/`, `assets/shaders/merge/` | Multi-scale tile pyramid alignment, optical flow / hybrid burst alignment, and spatial-temporal Wiener/pyramid RAW merging. |
| **Post-Processing Graph** | `processing/opengl/postpipeline/PostPipeline.java` + `Node` subclasses | Sequential GPU node graph executing demosaicing, denoising, tone mapping, sharpening, and Ultra HDR encoding. |
| **Device & Sensor Quirks** | `pro/Specific.java`, `pro/SensorSpecifics.java`, `settings/TunableRegistry.java`, `settings/PreferenceKeys.java` | OEM/SoC workarounds (e.g., dual-session flags, overridden black levels, custom color matrices) and runtime tuning via `DCIM/PhotonCamera/Tuning/DeviceSpecific.txt`. |
| **UI & ViewModels** | `ui/SplashActivity.java`, `ui/camera/CameraActivity.java`, `ui/camera/viewmodel/CameraFragmentViewModel.java` | Android UI layer, interactive viewfinder, histogram overlay, per-lens settings persistence, and `circularbarlib` manual controls. |
| **Native / Offline Tools** | `app/src/main/jniLibs/`, `tools/` | Prebuilt native libraries and standalone R&D utilities (e.g., Halide CPU burst alignment, FP16-normalized RAW pipeline prototyping). |

---

## 2. Computational Pipeline Execution Flow

When modifying image quality or debugging artifacts, trace data strictly in this order:

1. **Pre-Capture Metering:** `CaptureController` queries `IsoExpoSelector` and `FrameNumberSelector` using AE metadata and `Gyro` stability to build a burst `CaptureRequest` list.
2. **RAW Acquisition:** `ImageReader` (`ImageFormat.RAW_SENSOR`) collects frames into `ImageFrame` wrappers while `CaptureResult` metadata populates `Parameters` and `NoiseModeler`.
3. **Alignment & Merge (`HdrxProcessor`):**
   - Frames upload to `GLTexture` buffers (normalized or `uint16` Bayer).
   - `PyramidAlignment` / `FlowNetAlignment` computes motion vectors against a reference frame.
   - `PyramidMerging` fuses aligned Bayer frames into a single high-SNR master RAW buffer.
4. **PostPipeline Node Graph (`PostPipeline.java`):**
   - **Demosaic:** `Demosaic*` nodes (`assets/shaders/demosaic/`, `assets/shaders/amaze/`) convert Bayer CFA to RGB.
   - **Denoise & Impulse Removal:** `NoiseDetection` and spatial wavelet/bilateral shaders (`assets/shaders/denoise/`) suppress chroma/luma noise using `NoiseModeler` weights.
   - **Color & Tone Mapping:** White balance, CCM (`ColorCorrectionTransform`), `ExposureFusion*`, `LFHDR` (Local Laplacian / LTM in `assets/shaders/ltm/`), and global gamma/tone curves.
   - **Sharpening & Output:** `CaptureSharpening` / `Sharpen*` (`assets/shaders/capturesharpen/`, `assets/shaders/sharpening/`) and optional `processing/ultrahdr/` gainmap generation before final JPEG/DNG export.

---

## 3. Standard Development Workflows

### A. Building & Verifying via CLI
Always verify compilation after Java, resource, or Gradle edits:
```bash
# Assemble debug APK (includes circularbarlib module)
./gradlew assembleDebug

# Run static checks and unit tests
./gradlew lintDebug testDebugUnitTest

# Install and monitor runtime Camera2 / OpenGL logs on connected ARM64 device
./gradlew installDebug
adb logcat -v time | grep -E "PhotonCamera|GLProg|HdrxProcessor|CaptureController|AndroidRuntime"
```

### B. Adding or Modifying a `PostPipeline` Node & GLSL Shader
1. **Create/Edit Shader:** Place fragment or compute shaders in the matching domain folder under `app/src/main/assets/shaders/<domain>/`.
   - Declare explicit precision qualifiers (`precision highp float;`, `precision highp int;`, `precision highp sampler2D;`) — mobile GPUs (Adreno vs. Mali) differ aggressively on `mediump` overflow and denormals.
   - Guard against division-by-zero (`max(val, 1e-6)`) and NaN propagation, especially in LTM, ratios, and color space transforms.
2. **Implement Node Class:** Extend `Node` inside `processing/opengl/postpipeline/`.
   - Load the shader via `glProg.useAssetProgram(...)` (or the repository's `GLProg` helper).
   - Bind input `GLTexture` (`previousNode.WorkingTexture`), set uniforms from `basePipeline.mParameters` or `TunableRegistry`, and draw into `WorkingTexture`.
3. **Register in Graph:** Insert the node at the mathematically appropriate domain stage in `PostPipeline.java` (e.g., *linear Bayer* vs. *linear RGB* vs. *gamma-encoded sRGB*). Never mix linear-space operations after tone-mapping/gamma nodes.
4. **Memory Hygiene:** Reuse ping-pong textures managed by `GLBasePipeline` or explicitly `.close()` temporary `GLTexture` allocations immediately after the draw call to avoid GPU OOM crashes on high-MP sensors (48MP/50MP/200MP).

### C. Adding Sensor or OEM Workarounds
Do **not** hardcode device checks inside core `CaptureController` or `PostPipeline` math. Instead:
1. Add device/sensor capability flags in `pro/Specific.java` or `pro/SensorSpecifics.java`.
2. Support user/developer overrides through `DCIM/PhotonCamera/Tuning/DeviceSpecific.txt` (e.g., `isDualSessionSupported=true`, custom black level offsets, or stream fallback rules) and `settings/TunableRegistry.java`.
3. Ensure graceful fallback when an OEM HAL rejects specific Camera2 stream combinations (e.g., simultaneous `RAW_SENSOR` + YUV preview on auxiliary telephoto/ultrawide lenses).

---

## 4. Strict Engineering Constraints & Guardrails

- **Buffer & Native Memory Safety:** A burst of 15–30 16-bit RAW frames easily exceeds 500 MB of native memory. Always close `android.media.Image` and recycle/release direct `ByteBuffer` and `GLTexture` instances inside `try/finally` blocks, even if processing aborts early.
- **Android Lifecycle Leak Prevention:** Never hold strong references to `Activity`, `Fragment`, `View`, or `Context` inside `CameraFragmentViewModel`, static singletons, or background processing threads (`HdrxProcessor`). Use application context only where strictly required.
- **GPU Vendor Portability (Adreno / Mali / Xclipse):**
  - Avoid non-constant loop bounds where unrolling fails on older Mali drivers.
  - Do not rely on implicit type conversions in GLSL (`1` vs `1.0`), as Mali compilers strictly reject spec violations that Adreno silently accepts.
  - Keep texture formats explicit (`GL_RGBA16F`, `GL_R16UI`, etc.) and verify half-float clamping behavior (`0.0` to `65504.0`).

