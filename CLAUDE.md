# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

@AGENTS.md
@MEMORY.md
@ROADMAP.md

## Standing rules

- Reply in caveman mode, every message, until the user says "stop caveman". Reply in Turkish; keep code, commands, paths and errors exact.
- Keep tokens low: read only the files a task needs, no unrequested summaries.
- Every change goes into `CHANGELOG.md`. Update `ROADMAP.md` status and `MEMORY.md` state when a step finishes.
- One feature or fix per conversation. When it is finished, commit it and push to GitHub, then tell the user to run `/clear` before the next one.
- The phone is rooted (KernelSU) and the user allows root commands: run them as `su -c '<command>'` (logcat, dumpsys, am, input, screencap, reading app data). Ask first before anything destructive or hard to undo (wiping data, writing system partitions, uninstalling).

## Project

Vcam: fork of GrapheneOS Camera (CameraX), owner's repo `serdarkavri/VCam`. Target device: Samsung Galaxy S25 Ultra (Samsung HAL). Goal: better photo/video quality, Ultra HDR, HDR video, night mode, image processing. The app is the `:app` module; `:photon-core` and `:photon-circularbar` build the `photon/` submodule (clone with `--recurse-submodules`). `applicationId` `com.vcam.app`, source `namespace` still `app.grapheneos.camera` (renaming the source package is a separate, large step). Kotlin + viewBinding, `minSdk` 29, `compileSdk`/`targetSdk` 37. The owner lifted GrapheneOS's privacy constraints: network permission, closed-source libraries and cloud processing are allowed when a feature needs them.

## Commands

```
./gradlew build --no-daemon              # what CI runs (assemble + lint + unit tests)
./gradlew assembleDebug                  # debug APK, appId com.vcam.app.debug
./gradlew lint                           # lint config: app/lint.xml
./gradlew connectedDebugAndroidTest      # instrumented tests, needs device/emulator
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=app.grapheneos.camera.SelfTimerRegressionTest
```

- No JVM unit tests exist. All tests are instrumented, in `app/src/androidTest` (`*RegressionTest.kt`), and need a real camera/HAL.
- Build types: `debug` (suffix `.debug`, name "Vcam d"), `release`, `play` (suffix `.play`). Release and play are minified with R8.
- Signing: release/play are signed only if `keystore.properties` exists at repo root (gitignored). Without it they build unsigned.
- Java toolchain 17 in `app/build.gradle.kts`; CI uses JDK 25. Dependency versions live in `gradle/libs.versions.toml`; `gradle/verification-metadata.xml` pins checksums, so new or bumped dependencies need it updated.
- `versionCode` in `app/build.gradle.kts` also drives `versionName`.
- Only the `en` locale is kept (`localeFilters`).

## Architecture

Code map: `docs/index.md`. Read it before searching the code.

**Activities all derive from `MainActivity`** (`ui/activities/MainActivity.kt`, ~2100 lines, owns the UI and capture buttons). Manifest intent filters pick the variant:
- `MainActivity` / `CameraLauncher` alias: launcher + `STILL_IMAGE_CAMERA`.
- `SecureMainActivity`: `STILL_IMAGE_CAMERA_SECURE` (over lockscreen). Keeps captures in memory (`capturedItems`) and swaps `SharedPreferences` for `EphemeralSharedPrefs` (`util/SharedPrefs.kt`), so nothing persists. Auto-finishes on sleep.
- `VideoOnlyActivity`: `VIDEO_CAMERA`.
- `CaptureActivity` (`IMAGE_CAPTURE`) → `SecureCaptureActivity`, `VideoCaptureActivity` (`VIDEO_CAPTURE`): intent-driven capture for other apps, with a confirm screen and a result URI.
- Secure variants use `MoreSettingsSecure`; others use `MoreSettings`.

**`CamConfig`** (~3000 lines) is the core. One instance per `MainActivity`. It holds all settings (`SettingValues.Key`/`Default`, persisted via SharedPreferences), `CameraMode` (QR_SCAN, AUTO, FACE_RETOUCH, PORTRAIT, NIGHT, HDR, CAMERA, VIDEO; each carries a CameraX `ExtensionMode`), camera selection (front/rear and lens probing), and the CameraX lifecycle: `ProcessCameraProvider`, `Preview`, use-case binding, camera state observer, and recovery when another app takes or returns the camera (`CameraManager.AvailabilityCallback`). Changing camera behaviour almost always means editing this file.

**Capture pipeline** (`capturer/`): `ImageCapturer` → `ImageSaver` (JPEG post-processing, crop, EXIF, writes to MediaStore/SAF/foreign output URI) and `VideoCapturer` (recording, pending-file cleanup via `deleteStalePendingRecordings`, called from `App.onCreate`). `ImageSaver` reaches the private `ImageUtil#cropJpegByteArray` by reflection; the R8 keep rule in `app/proguard-rules.pro` is required, so keep both in sync. Night and PhotoFoto take a separate burst path: `NightCapturer` → `NightBurst` (Camera2 RAW) → `PhotonEngine` / `VcamPlus` in `:photon-core` → `ImageSaver`.

**Captured media** (`CapturedItems.kt`): `CapturedItem` is a parcelable `(type, dateString, uri)`. File names are `IMG_`/`VID_` plus timestamp. The name is the last record of capture time once EXIF is stripped, so changes to the name format break timestamp recovery. Output may go to MediaStore or a user-chosen SAF tree, and both paths must stay working.

**`App`** (Application): tracks the foreground `MainActivity` (`ActivityLifeCycleHelper`), shared location fetching (fused provider preferred, 15 min max age), and screen-keep-on timer.

Other packages: `ui/` (settings dialog, bottom tab layout, gallery `InAppGallery`, `VideoPlayer`, zoom/exposure bars), `analyzer/QRAnalyzer` (QR scanning via ZXing), `notifier/SensorOrientationChangeNotifier`, `util/`, `ExifHelper`.

**Vendored forks** in `app/src/main/java/androidxc/`: `exifinterface/media/ExifInterface*.java` (AndroidX ExifInterface, 8.5k lines) and `camera/core/impl/utils/Exif.java` (CameraX). Package is `androidxc`, not `androidx`. Lint suppressions for them are in `app/lint.xml`. Treat them as third-party: avoid reformatting or broad edits.

## Testing notes

Instrumented tests share helpers in `app/src/androidTest/java/app/grapheneos/camera/`: `launchCaptureSession`, `awaitShutterReady`, `awaitConfirmScreen` (`CaptureSessions.kt`), `waitUntil` (`WaitUntil.kt`), `ScreenAwakeRule`, plus fixtures for JPEGs, recordings and stalled MediaProvider/mediaserver. Tests are timing-sensitive; use `waitUntil` instead of sleeps.

## Skills (load on demand)

Do not `@` import skill files here: it costs about 18k tokens in every session. Load only the skill the task needs. If a skill conflicts with this file or `AGENTS.md`, this file and `AGENTS.md` win.

- `android-camerax`: CameraX work.
- `samsung-oneui-camera`: Samsung HAL, vendor tags, lenses.
- `photoncamera-dev`: the `photon/` submodule. Read its `app/src/...` paths as `photon/app/src/...`.
- `goscamera`: GrapheneOS Camera base. The `applicationId` here is `com.vcam.app`.
- REA (shipped APKs and binaries, not this repo's source): read `~/.agents/skills/reverse-engineer-anything/SKILL.md`.
