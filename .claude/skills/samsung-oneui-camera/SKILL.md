---
name: samsung-oneui-camera
description: Engineering guide for Samsung One UI Camera architecture, ProVisual Engine image processing pipeline, and Galaxy Camera2 / CameraX integration. Use when building or optimizing camera apps for Samsung Galaxy devices (One UI 7/8/9+), leveraging Samsung CameraX/Camera2 Vendor Extensions (Nightography, Super HDR, Bokeh), handling ISOCELL Tetra2pixel/Nonapixel remosaic & RAW quirks, mapping logical/physical multi-lens zoom, or replicating ProVisual Engine computational photography in custom GLSL/Vulkan pipelines.
license: Apache-2.0
compatibility: Samsung Galaxy devices running One UI (Android 14–17+), Exynos / Snapdragon ISP + NPU, Camera2 API (FULL / LEVEL_3) and Jetpack CameraX 1.7.0+.
metadata:
  ecosystem: Samsung One UI / Galaxy Camera (com.sec.android.app.camera)
  isp-pipeline: Samsung ProVisual Engine / UniHAL
  apis: CameraX Extensions, Camera2Interop V2, ISOCELL RAW / GainMap Ultra HDR
---

# Samsung One UI Camera & ProVisual Engine Engineering Skill

You are engineering, integrating, or tuning camera and computational photography software targeting **Samsung One UI** and **Galaxy ISOCELL / Sony multi-sensor hardware**.

Samsung's stock camera (`com.sec.android.app.camera`) and **Expert RAW** rely on a closed-source middleware layer (**Samsung UniHAL + ProVisual Engine**) running across the ISP, DSP/NPU, and GPU. Third-party or custom open-source apps (such as CameraX apps or PhotonCamera forks) interact with this stack through **Android Camera2 / CameraX Vendor Extensions**, **Logical Multi-Camera Zoom Ratios**, or **Raw Sensor Bypass (`RAW_SENSOR`)**.

---

## 1. How Samsung One UI's ProVisual Engine Processes Images

Understanding Samsung's internal pipeline is essential whether you are invoking it via Extensions or bypassing/emulating it in a custom RAW processor:

1. **ISOCELL Multi-Mode Readout (Tetra / Nonapixel / Tetra²pixel):**
   - High-MP sensors (50MP / 200MP, e.g., ISOCELL HP2) default to **pixel-binned 12MP** (`4-in-1` or `16-in-1`) for high full-well capacity and fast readout, or **24MP** (Expert RAW / Camera Assistant fusion fusing 12MP high-DR + 50MP detail), or **Adaptive Pixel** in-sensor crop (`2x` / `4x` / `10x` lossless optical-quality crop via hardware/NPU remosaic).
2. **Zero-Shutter-Lag (ZSL) Ring Buffer & Gyro-Guided Frame Selection:**
   - The HAL continuously buffers full-resolution YUV/RAW frames. At shutter press, **AI Frame Selection** scores candidate frames using OIS/Gyro telemetry and subject motion vectors to prevent motion blur (a classic One UI tuning trade-off configurable in Good Lock *Camera Assistant* via "Quick tap shutter" vs. "Prioritize focus over speed").
3. **Multi-Frame Temporal Merge & AI ISP (Nightography / Multi-Frame HDR):**
   - Underexposed and base-exposed frames are aligned via optical flow / gyro homography and fused in the linear domain.
   - An NPU-driven **Semantic Segmentation Engine** generates per-class masks (sky, skin/face, hair, foliage, text/documents, pets) so tone mapping, white balance, and noise reduction apply distinct regional weights.
4. **Object-Aware Engine, Detail Enhancer & Super HDR (`JPEG_R`):**
   - **Tone & Color:** Local Laplacian / bilateral HDR compression preserves highlight roll-off while generating an **ISO 21496-1 / Android Ultra HDR Gain Map** (**Super HDR**) for high-nit AMOLED display rendering.
   - **Sharpening & Texture:** Historically aggressive unsharp-masking + halo ringing in older One UI builds is moderated by multi-scale deconvolution and NPU texture synthesis ("Picture softening" in Camera Assistant attenuates high-frequency post-sharpening).
   - **16-bit Linear DNG (Expert RAW):** Outputs stacked, demosaiced **16-bit Linear DNG** (already multi-frame merged and denoised, up to 30-frame bursts in One UI 9.5+ architectures) rather than single-frame unmerged Bayer RAW.

---

## 2. Integration Paths for Android Developers on One UI

Choose the exact architecture matching your product goal—**never mix OEM Extensions and custom RAW pipelines in the same session**:

| Goal on Samsung Galaxy | Recommended API Path | Pipeline Owner | Key Limitation |
| :--- | :--- | :--- | :--- |
| **Use Samsung's Official Nightography, Portrait Bokeh, Super HDR & Scene Tuning** | **CameraX 1.7+ `ExtensionSessionConfig`** (or Camera2 `CameraExtensionSession`) | Samsung UniHAL / ProVisual Engine | `ImageAnalysis` and `RAW_SENSOR` cannot be bound simultaneously in an Extension session. |
| **Seamless `0.6x -> 1x -> 2x -> 3x -> 5x -> 10x+` Lens Switching & 10-bit HDR Video** | **Logical Back Camera (`DEFAULT_BACK_CAMERA`) + `setZoomRatio()` + `SessionConfig` Feature Groups** | Samsung Logical Multi-Camera HAL | Direct physical ID binding breaks smooth optical handoff and OIS pre-warming. |
| **Custom Computational Photography (e.g., PhotonCamera HDRX / Custom GLSL Stack)** | **Camera2 `ImageFormat.RAW_SENSOR` + Physical Lens Discovery + Custom GPU Pipeline** | Your App (OpenGL ES / Vulkan) | Samsung blocks 3rd-party apps from unbinned 50MP/200MP `RAW_SENSOR`, DCG vendor opcodes, and 60fps RAW readout on most retail firmware. |

---

## 3. Production Rules for Samsung Galaxy Hardware & One UI

### A. Invoking ProVisual Engine via CameraX `ExtensionSessionConfig` (1.7.0+)
Samsung exposes its proprietary multi-frame processing through Android's standard OEM Extensions (`ExtensionMode.AUTO`, `NIGHT`, `HDR`, `BOKEH`, `FACE_RETOUCHING`)—replacing the deprecated legacy `SCamera SDK` for general apps:
1. Query `ExtensionsManager.getInstance(context, cameraProvider)` (suspending) and verify `isExtensionAvailable(cameraSelector, mode)`.
2. Build an **`ExtensionSessionConfig(mode, useCases = listOf(preview, imageCapture))`** and bind to lifecycle.
3. Enable **Postview** and **Capture Process Progress** callbacks (`onPostviewBitmapAvailable`, `onCaptureProcessProgressed`)—Samsung's `NIGHT` mode captures and fuses bursts over 1–4 seconds and reports real-time progress percentages to drive shutter ring animations.
4. Enable **Ultra HDR (`OUTPUT_FORMAT_JPEG_ULTRA_HDR`)** when `ImageCaptureCapabilities` reports support so photos render with One UI Gallery's **Super HDR** dynamic range.

### B. Multi-Lens Discovery & Logical vs. Physical Camera Handling
Samsung flagships (e.g., Galaxy S Ultra series) feature 4 rear sensors (`0.6x` Ultra-Wide, `1.0x` Main Wide, `3.0x` Telephoto, `5.0x`/`10.0x` Periscope Super-Telephoto):
- **Standard / Video Apps:** Always bind the **logical** rear camera (`Camera ID "0"`) and drive transitions exclusively through `cameraControl.setZoomRatio(ratio)` within `cameraInfo.zoomState`. One UI 9+ specifically optimizes logical zoom transitions to prevent frame drops during video recording.
- **RAW / Pro Camera Apps (PhotonCamera-style):**
  - Enumerate `CameraCharacteristics.getPhysicalCameraIds()` on the logical camera **and** scan standalone `cameraIdList` entries.
  - Note that on many Galaxy ROMs, auxiliary telephoto or ultrawide physical IDs either restrict `RAW_SENSOR` depending on SoC (Snapdragon vs. Exynos) or reject dual `RAW_SENSOR` + high-res `YUV_420_888` streams unless configured carefully. Always verify `SCALER_STREAM_CONFIGURATION_MAP` per physical ID and catch `IllegalArgumentException` gracefully with a safe stream fallback.
  - Never expect 50MP or 200MP unbinned `RAW_SENSOR` sizes via public Camera2 `StreamConfigurationMap`; Samsung's HAL exposes the **12MP pixel-binned Bayer RAW** stream (`~4000x3000`) to third-party Camera2 clients while reserving remosaiced 50MP/200MP streams for privileged system/vendor signatures.

### C. Samsung-Specific Quirks, Vendor Tags & Workarounds
1. **Vendor Tags (`samsung.android.*` / `com.samsung.*`):**
   - Private vendor keys (e.g., internal phase-AF metadata, multi-camera sync, Dual Conversion Gain, or custom metering modes) are restricted or undocumented across One UI versions. Never crash if a vendor `CaptureRequest.Key` or `CaptureResult.Key` throws `IllegalArgumentException`—always inspect `CameraCharacteristics.getAvailableCaptureRequestKeys()` dynamically at runtime.
2. **Shutter Lag & Moving Subjects (Motion Blur Mitigation):**
   - When implementing custom burst capture on Galaxy sensors, bias `IsoExpoSelector` toward shorter shutter speeds (`<= 1/125s` indoors when gyro/subject motion is detected) and compensate via multi-frame temporal SNR stacking rather than long single-frame exposures—directly addressing the #1 user complaint with stock One UI indoor motion blur.
3. **Over-Sharpening & Tone Mapping Balance (Emulating "Natural" ProVisual Look):**
   - When designing GLSL post-processing for Samsung ISOCELL sensors:
     - Apply **Green Channel Equilibrium** before demosaicing, as quad/nona-binned ISOCELL CFA micro-lenses can exhibit slight `Gr/Gb` imbalance near sensor edges.
     - Use **Dynamic Vignetting / Lens Shading Map (`STATISTICS_LENS_SHADING_CORRECTION_MAP`)** strictly in linear space; large `1/1.3"` Samsung main sensors exhibit strong radial falloff that amplifies corner chroma noise if boosted after tone mapping.
     - Pair **Local Laplacian Tone Mapping (LTM)** with **Ultra HDR Gain Map (`processing/ultrahdr/`)** output and soft edge-aware deconvolution (avoiding hard high-radius USM halos).
4. **System Package & Companion Boundaries:**
   - Pre-installed `com.sec.android.app.camera` is signed with Samsung's private platform key; third-party builds must use a distinct `applicationId`.
   - Deep links to Samsung Gallery (`com.sec.android.gallery3d`) or Bixby Vision must be wrapped in `PackageManager` resolution checks (`resolveActivity != null`) with graceful Android `MediaStore` fallbacks.

---

## 4. Verification & Testing Checklist on Galaxy Devices

