# Vcam code map

Read this before searching. Names only, no line numbers. In the file lists, `A/` means `app/src/main/java/app/grapheneos/camera/`.

## Modules

- `:app`: the camera app.
- `:photon-core`: Java entry into Photon (`photon-core/src/main/java/com/vcam/photon/`) and the build of the Photon sources. `PatchPhotonSources` in `photon-core/build.gradle.kts` compiles a patched copy; the submodule itself is not edited.
- `:npu-denoise`: `com.vcam.npu.NpuDenoiser` (NAFNet on the Hexagon NPU via LiteRT + QNN); app side `capturer/NpuJpeg.kt`, called from `ImageSaver.denoiseOnNpu`; toggle `CamConfig.npuDenoise`.
- `:vcam-render`: `com.vcam.render.RustRenderer` + Rust RAW renderer (`vcam-render/rust/src/lib.rs`, `vcam-render/rust/src/viewfinder.rs`, `vcam-render/src/main/cpp/jni.cpp`). Processes Photon HDRX 16-bit FP16 Bayer output (with optional viewfinder-guided spatial HDR tone and linear color) before JPEG encode; toggle `CamConfig.rustRender`.
- `:photon-circularbar`: builds `photon/circularbarlib/`.
- `photon/`: git submodule, PhotonCamera fork.
- `app/src/main/java/androidxc/`: vendored `ExifInterface` and `Exif`. Avoid edits.

## Capture flow

- Photo: `ImageCapturer.takePicture` → CameraX → `ImageSaver` (`onCaptureSuccess`, `extractJpegBytes`, `saveImage`, `generateThumbnail`).
- Burst (Night and PhotoFoto, `isPhotonBurst`): `ImageCapturer` → `NightCapturer.capture` → `NightBurst` (CameraX released, Camera2 RAW burst, plan from `PhotonBurstEngine`) → `PhotonEngine.process` (with `SamsungColour`, then `renderWithRust` + `ViewfinderColour` when `rustRender` is on, else Photon `PostPipeline`) → `ImageSaver.saveRenderedJpeg`; preview via `restartPreview`.
- Burst with "Keep camera open" (`CamConfig.persistentSession`): CameraX is not bound; `CamConfig.startBurstSession` opens `BurstSession` (Camera2 viewfinder on `MainActivity.sessionView` + RAW reader). `NightBurst` borrows the open session (`openSession`); lenses other than the main one fall back to the path above. Zoom, tap focus and exposure go through `CamConfig.setZoomRatio`/`setLinearZoom`/`setExposureIndex` and `BurstSession.focusAt`.
- Viewfinder mode (`isViewfinderMode`): no ImageCapture; `ImageCapturer` → `ViewfinderStacker.capture` (AE/AWB lock via `CamConfig.setCaptureLock`) → ImageAnalysis frames → `VStackNative` (`app/src/main/cpp/`, `libvcamstack`) → NV21 → `YuvImage` JPEG → `ImageSaver.saveRenderedJpeg`.
- Video: `VideoCapturer.startRecording` → `onRecordEvent` → `saveOutput`.

## Where to change

| Task | Start here |
| :--- | :--- |
| Photo capture and save | `capturer/ImageCapturer.kt`, `capturer/ImageSaver.kt` |
| Video | `capturer/VideoCapturer.kt`; binding in `CamConfig.startCamera` |
| Burst exposure and timing | `NightCapturer.kt`, `NightBurst.kt`, `BurstEngine.kt`, `PhotonEngine.plan`, `VcamPlus.plan` |
| Camera kept open in burst modes | `capturer/BurstSession.kt`, `CamConfig.startBurstSession`/`closeBurstSession`, `MainActivity.showSessionView` |
| VcamPlus colour | `VcamPlus.frontColour`, `writeLook`, `tone`; bump `LOOK_VERSION` when constants change |
| VcamPlus face brightness | `VcamPlus.faceLift`, `liftWeight` |
| Sam Engine tone (VcamPlus) | `photon-core/.../SamTone.java` (curves, bump `VERSION`), `PhotonEngine.beforeEncode`, `CamConfig.samEngine` |
| White balance, natural processing | `CamConfig.applyColorSettings`; burst: `NightBurst.whiteBalanceRequest`, `PhotonEngine.neutralPoint` |
| New setting | key and default in `CamConfig.SettingValues`, load in `loadSettings`; panel: `res/layout/settings.xml` + `ui/SettingsDialog.kt` (`showOnlyRelevantSettings`); full page: `res/layout/more_settings.xml` + `MoreSettings.kt` |
| Lens and zoom | `CamConfig.toggleCameraSelector`, `ui/seekbar/ZoomBar.kt`, `util/CameraControl.kt`; burst: `NightCapturer.pickLens` |
| Modes and tabs | `CameraMode`, `CamConfig.buildTabs`, `switchMode`, `ui/BottomTabLayout.kt` |
| Ultra HDR | `CamConfig.isUltraHdrSupported`, `ImageSaver.processUltraHdrExif`, `hasGainMapMarkers` |
| HDR video | `CamConfig.isHdrVideoSupported`, `capturer/LimitedRangeHlg.kt` |
| 60 fps, Samsung vendor tags | `util/SamsungTags.kt`, `CamConfig.isFps60Supported`, `preferSamsungVideoCamera` |
| Look and feel (themes, shapes, type, shutter, buttons) | `docs/m3e.md`, `res/values/themes.xml`, `res/values/styles_m3e.xml`, `res/layout/activity_main.xml` |
| Capture for other apps | `CaptureActivity.kt`, `VideoCaptureActivity.kt`, `util/ForeignOutputUri.kt` |
| Storage | `CapturedItems.kt`, `ImageSaver.saveToMediaStore`, `obtainOutputUri`, `VideoCapturer.saveOutput` |
| Camera lost and returned | `CamConfig.onCameraStateChanged`, `onCameraLost`, `awaitCameraReturn` |

Device log tags: `BurstSession`, `NightBurst`, `NightCapturer`, `PhotonEngine`, `SamTone`, `VcamPlus`, `ViewfinderStack`, `ViewfinderStacker`.

## Big files: grep, do not read whole

- `CamConfig.kt` (~3000 lines)
  - settings: `SettingValues`, `loadSettings`, `reloadSettings`
  - lifecycle: `initializeCamera`, `startCamera`, `releaseCamera`
  - modes: `availableModes`, `loadTabs`, `switchMode`, `probeExtension`, `isBurstSupported`
  - controls: `toggleTorchState`, `toggleFlashMode`, `toggleAspectRatio`
- `MainActivity.kt` (~2200 lines)
  - preview effects: `showPreviewTransition`, `startBurstAnimation`, `stopBurstAnimation`, `animateFocusRing`
  - input: `onKeyDown`, `onTouch`, `onScale`, `onSingleTapConfirmed`, `onDoubleTap`, `onFling`
  - tabs: `onTabSelected`, `finalizeMode`, `repositionTabLayout`
  - other: `checkPermissions`, `requestLocation`, `openGallery`, `updateThumbnail`, `onDeviceAngleChange`, `onScanResultSuccess`
- `SettingsDialog.kt`: `showOnlyRelevantSettings`, `updateVideoQuality`, `getAvailableQualities`, `updateFlashMode`, `updateTimerDuration`
- `InAppGallery.kt`: `editCurrentMedia`, `deleteCurrentMedia`, `shareCurrentMedia`, `showCurrentMediaDetails`, `toggleUIState`
- `VideoCapturer.kt`: `prepareRecording`, `startRecording`, `stopRecording`, `checkFreeStorage`, `muteRecording`, `deleteStalePendingRecordings`
- `PhotonEngine.java`: `init`, `awaitReady`, `plan`, `copyFrame`, `process`, `prepareFrames`, `selfTest`

## All source files

`A/`
- `App.kt`: Application; shared location, keep-screen-on timer.
- `ActivityLifeCycleHelper.kt`: activity lifecycle callbacks.
- `AutoFinishOnSleep.kt`: finishes activities when the screen turns off.
- `BlurBitmap.kt`: bitmap blur.
- `CamConfig.kt`: camera state, settings, CameraX binding, `CameraMode`.
- `CapturedItems.kt`: `CapturedItem`, share and edit, MediaStore and SAF listing.
- `ExifHelper.kt`: fixes and clears EXIF.
- `GSlideTransformer.kt`: gallery page transition.
- `GallerySliderAdapter.kt`: gallery pager adapter, image downscaling.
- `LocationSelection.kt`: picks the best location fix.
- `NumInputFilter.kt`: numeric input range filter.
- `TunePlayer.kt`: shutter, recording and timer sounds.

`A/analyzer/`
- `QRAnalyzer.kt`: ZXing frame analyzer.

`A/capturer/`
- `ImageCapturer.kt`: shutter handling; routes to CameraX or `NightCapturer`.
- `ImageSaver.kt`: pipelined JPEG save, crop, EXIF, MediaStore, SAF, foreign URI.
- `ImageSaverException.kt`: save error type.
- `VideoCapturer.kt`: recording, pending-file cleanup, thumbnails.
- `LimitedRangeHlg.kt`: limited-range HLG for the video encoder.
- `NightCapturer.kt`: Night and PhotoFoto orchestration, lens pick.
- `NightBurst.kt`: Camera2 RAW burst; `burstHandler` thread.
- `BurstSession.kt`: Night/PhotoFoto Camera2 session kept open (viewfinder + RAW), lent to `NightBurst`.
- `BurstEngine.kt`: `BurstEngine` interface, `PhotonBurstEngine`.
- `ViewfinderStacker.kt`: viewfinder mode analyzer and shot; `VStackNative` JNI.

`app/src/main/cpp/`
- `vstack.cpp`, `vstack.h`: frame alignment, ghost-rejecting merge, NV21 rotation and mirror. `vstack_jni.cpp`: JNI.
- `samsung_probe.cpp`: `dlopen` + factory call for `util/SamsungLibProbe.kt` (same `libvcamstack`).

`A/ui/`
- `BottomTabLayout.kt`: mode tabs.
- `CountDownTimerUI.kt`: self-timer.
- `CustomGrid.kt`: viewfinder grid.
- `DialogUtil.kt`: dialogs with display cutouts.
- `QROverlay.kt`: QR scan frame.
- `QRToggle.kt`: QR format toggle.
- `SettingsDialog.kt`: in-camera settings panel.
- `SettingsFrameLayout.kt`: panel touch interception.
- `ViewfinderGlass.kt`: "Liquid Glass" look (AGSL panes over a small `PixelCopy` of the viewfinder), started and stopped by `MainActivity.updateGlass`.
- `SettingsGroup.kt`: segmented list (rows are `ListItemLayout` > `ListItemCardView`), used by the panel and the full settings page.
- `ZoomableImageView.kt`: gallery pinch zoom.
- `fragment/GallerySlide.kt`: gallery view holder.
- `seekbar/ExposureBar.kt`, `seekbar/ZoomBar.kt`: exposure and zoom sliders.

`A/ui/activities/`
- `MainActivity.kt`: base of the camera activities; UI, gestures, buttons.
- `SecureMainActivity.kt`: camera over the lock screen.
- `VideoOnlyActivity.kt`: video camera intent.
- `CaptureActivity.kt`: image capture intent with confirm screen.
- `SecureCaptureActivity.kt`: secure image capture intent.
- `VideoCaptureActivity.kt`: video capture intent.
- `SecureActivity.kt`: interface for secure variants (preferences).
- `InAppGallery.kt`: gallery viewer.
- `VideoPlayer.kt`: video playback.
- `MoreSettings.kt`: settings page, engine switches and self-tests.
- `MoreSettingsSecure.kt`: secure variant.
- `QrTile.kt`: QR scanner entry from a quick tile or lock screen.

`A/util/`, `A/ktx/`, `A/notifier/`
- `BitmapUtils.kt`: `setBlurBitmapCompat`.
- `CameraControl.kt`: zoom helpers.
- `ForeignOutputUri.kt`: checks that an `EXTRA_OUTPUT` URI may be written.
- `ImageDecoderUtils.kt`: `ImageResizer`.
- `IntentUtils.kt`: parcelable extras compat.
- `OneAtATimeStarter.kt`: blocks double activity starts.
- `SamsungLibProbe.kt`: Samsung libraries test (13.1), loads Samsung's camera processing libraries through `cpp/samsung_probe.cpp`.
- `PackageManagerUtils.kt`: `resolveActivity` compat.
- `SamsungTags.kt`: Samsung and vendor camera tags.
- `SharedPrefs.kt`: `EphemeralSharedPrefs`.
- `Utils.kt`: durations, storage URIs, pending flag.
- `PreviewView.kt`: `applyPreviewRatio`.
- `SystemSettingsObserver.kt`: system setting changes.
- `SensorOrientationChangeNotifier.kt`: device angle and level.

`photon-core/src/main/java/com/vcam/photon/`
- `PhotonEngine.java`: the only entry from Vcam into Photon.
- `VcamPlus.java`: quicker burst and own colour look on top of Photon.
- `SamsungColour.java`: VcamPlus develops RAW with the camera's own white balance and colour matrix (Samsung `gainsSwIsp`/`transformSwIsp` from the capture result, else the standard ones), patched into Photon's `Parameters.ReCalcColor` by `PatchPhotonSources.useCameraColour`.
- `ViewfinderColour.java`: lines a VcamPlus photo up with the viewfinder frame cell by cell and fits a white balance and 3x3 colour matrix to it, before JPEG encoding; its report goes to the EXIF description (`PhotonEngine.beforeEncode`, hooked into `HdrxProcessor` by `PatchPhotonSources`).

## Photon submodule

Java root: `photon/app/src/main/java/com/particlesdevs/photoncamera/`

- `api/`: camera enumeration and Camera2 helpers.
- `capture/`: `CaptureController`.
- `control/`: gyro, touch focus, countdown.
- `pro/`: device and sensor quirks.
- `processing/`: `processor/HdrxProcessor`, `postpipeline/PostPipeline`, `parameters/IsoExpoSelector`, `parameters/FrameNumberSelector`, `render/Parameters`, `opengl/`.
- `settings/`, `ui/`, `gallery/`, `util/`.

Shaders: `photon/app/src/main/assets/shaders/`. Native: `photon/app/src/main/cpp/`.

## Tests, CI, notes

- `app/src/androidTest/java/app/grapheneos/camera/`: instrumented `*RegressionTest.kt`; helpers `CaptureSessions.kt`, `WaitUntil.kt`, `ScreenAwakeRule.kt`.
- CI: `.github/workflows/build.yml`, `release.yml`.
- Camera hardware notes: `docs/hardware.md`.
- Material 3 Expressive UI (ROADMAP Faz 15): design brief, decisions, component map `docs/m3e.md`; tokens `res/values/styles_m3e.xml`; local resource check `tools/resvalidate/check_res.sh` (Termux, aapt2; setup in its header).
- Sam Engine (ROADMAP Faz 12): pair protocol and measurements `docs/sam-engine.md`; pair measuring tool `tools/samfit/samfit.cpp` (Termux, not in Gradle).
