# Changelog

Vcam is a fork of GrapheneOS Camera (upstream version 95). Newest entry on top.

## v1.3.5

- Fix: with 60 fps on, the front camera showed "Failed to open camera due to an OS or hardware issue" and stayed dead. When CameraX refuses the 60 fps session for a camera and quality, the pair is remembered, a notice says so, and the camera binds again at the normal frame rate.

## v1.3.4

- 60 fps video now binds the session the way the Samsung HAL records 4K at 60: only preview and video (no in-video snapshot stream), plain setters instead of the feature group, `setTargetFrameRate(60..60)` on both preview and video, plus the AE range and listed Samsung tags. EIS through the feature group and HDR are off at 60 fps. Bitrate is raised to 60 Mbps for 4K60 and 28 Mbps for lower qualities.

## v1.3.3

- 60 fps camera choice falls back to the main physical lens (`56`, rear) or the wide front sensor (`3`) when the ProVisual ids (`20`, `90`) are not usable. The 60 fps message now lists every camera id CameraX can use, which shows at a glance whether the Samsung ids are visible without root.

## v1.3.2

- 60 fps video: with the switch on, the Samsung ProVisual cameras (id `20` rear, `90` front) are selected when CameraX lists them; otherwise the default camera is kept. HDR video is turned off while 60 fps is on, because the Samsung HAL refuses 4K at 60 together with 10-bit HDR.
- The vendor path now carries the frame rate (AE range 60 plus the Samsung tags, including `samsungSDK` and `enableMCTFwithReferenceFrame`) and skips CameraX's own 60 fps request, which the standard stream map caps at 30.
- A message after each 60 fps bind reports which camera id and how many Samsung tags were used.

## v1.3.1

- 60 fps now also tries the Samsung vendor path: the AE target range plus the `samsung.android.control.recordingMaxFps`/`recordingMinFps`/`recordingHint`/`samsungCamera` and `samsung.android.uniplugin.fps` tags, through Camera2 interop, because the Samsung HAL lists 4K only at 30 fps in the standard stream map. Only tags the camera lists in `availableCaptureRequestKeys` are used. If the session then fails, they are turned off for the rest of the process and the camera rebinds.

## v1.3.0

- 60 fps video on the rear and front camera (roadmap Phase 2). New "60 fps" switch in the quick settings panel, video mode only, off by default; shown when the camera reports a frame rate range reaching 60. With EIS available it is requested as `GroupableFeature.FPS_60` in the feature group (priority: quality, 60 fps, HDR, stabilization); otherwise through `VideoCapture.Builder.setTargetFrameRate(60..60)`. If CameraX has to drop it, a notice says so.

## v1.2.1

- HDR video is now recorded as limited-range HLG, like the Samsung camera does. CameraX asked the encoder for full-range HLG, which players showed washed out. The encoder data space is changed through CameraX's internal encoder factory (reflection plus an R8 keep rule); if that ever fails the recording stays full-range HDR.

## v1.2.0

- HDR video (roadmap Phase 2). New "HDR video" switch in the quick settings panel, video mode only, off by default. Shown only when the camera reports `HLG_10_BIT`. Records 10-bit HLG; with EIS on it is requested as `GroupableFeature.HDR_HLG10` in the feature group, otherwise through the preview and video dynamic range setters.
- If CameraX has to drop HDR to satisfy the other settings, a notice says the recording is SDR.
- In-video snapshots are re-probed per HDR state.

## v1.1.2

- Fix: Ultra HDR never took effect while "Remove EXIF after capture" was on, which is its default. Ultra HDR now works with it; EXIF is removed from the HDR file too. If that removal ever drops the gain map, the photo is saved as plain JPEG rather than keeping the EXIF.

## v1.1.1

- Fix: the Ultra HDR switch never appeared because its visibility was decided at startup, before the camera provider was ready. It is now checked each time the settings panel opens.

## v1.1.0

- Ultra HDR photos (roadmap Phase 1). New "Ultra HDR" switch in the quick settings panel, photo mode only, off by default. The switch is shown only when the camera reports `OUTPUT_FORMAT_JPEG_ULTRA_HDR`; if it never appears, the S25 Ultra's HAL does not expose Ultra HDR to third-party apps.
- Ultra HDR captures are saved as the camera produced them. If rewriting the EXIF would drop the gain map, the original bytes are kept. A capture that needs a crop is saved uncropped. "Remove EXIF after capture" keeps plain JPEG.

## v1.0.0

First Vcam release, based on GrapheneOS Camera 95.

- Rebrand: app name "Vcam", `applicationId` `com.vcam.app` (debug build `com.vcam.app.debug`).
- Releases are signed with the Vcam signing key and published by the `Release` workflow on `v*` tags.
- Project docs: `CLAUDE.md`, `AGENTS.md`, `MEMORY.md`, `ROADMAP.md`, `CHANGELOG.md`.
