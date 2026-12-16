# Ccam

Ccam is a custom camera app for the **Motorola Edge 60 Pro** (MediaTek MT6897, Android 17). It is video-first and reaches the phone's hidden lenses through Shizuku, which the stock Camera2 API does not expose to normal apps.

## Why Ccam

- **Records 4K at 60 fps on every back lens.** The stock app's combined camera is limited to 30 fps. Ccam opens the main, ultrawide and telephoto sensors directly, so each records 4K60.
- **Writes 4K60 directly to the encoder.** The camera feeds the video encoder with no GPU copy in between. Clips hold a steady 60 fps.
- **Switches cameras mid-clip.** You can change lens, or move to the front camera and back, while recording.

## Features

**Video**
- Resolution and frame rate: 4K or FHD, at 30 or 60 fps.
- Lens buttons: 0.5x, 1x, 2x and 3x, plus pinch zoom.
- Switch lens while recording.
- Switch between the back and front cameras while recording. Each camera stretch is recorded as its own part, and the parts are joined into one MP4 at stop with no re-encoding.
- **Smooth zoom** (optional, MORE > SMOOTH ZOOM): two lenses stream at once. At a lens change the preview crossfades between them and lines up their framing.
- **Dual video:** back and front cameras recorded together, with the front as an inset, for reaction videos.
- Timelapse.
- **Slow motion** (MORE > SLOW MOTION): 1080p at 120 fps or 720p at 240 fps on the main lens, through MediaTek's slow-motion mode. Plays back 4x or 8x slower, no sound.
- **10-bit HDR video** (MORE > HDR): HLG, BT.2020, HEVC Main 10, on the back camera alone (not with the front camera, dual video or smooth zoom).
- **Quality and codec** (MORE): High, Standard or Small bitrate; HEVC or H.264.
- Volume buttons start and stop recording, or take a photo.
- **Slow motion** (MORE > SLOW MOTION): 1080p at 120 fps or 720p at 240 fps on the main lens, saved as a silent 30 fps clip that plays 4x or 8x slower.
- Video stabilization (electronic up to 4K30, optical always).

**Photo**
- Photo, Portrait (subject segmentation background blur), Night (multi-frame) and Pro (manual ISO, shutter, focus and white balance).
- Flash: off, auto or on. Self-timer.
- Ultra-res mode.

**More modes**
- Panorama with a guide and on-device stitching.
- Tilt-shift and long exposure.
- QR/barcode scan and document scan.

**Power**
- The camera pauses after 60 s idle (tap to resume) to keep the phone cool.

## Requirements

- Motorola Edge 60 Pro (camera IDs and limits are tuned for its MediaTek camera stack; other phones may work partly).
- Android 13 or newer (minSdk 33).
- [Shizuku](https://shizuku.rikka.app/) installed and running. Grant Ccam access on first launch. Without Shizuku, only the cameras Android exposes to normal apps are available.

## Build

Requires JDK 21 and the Android SDK (compileSdk 37). `local.properties` must point at your SDK.

```powershell
./gradlew assembleDebug
```

```powershell
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Unit tests (panorama stitching, lens alignment, MP4 join):

```powershell
./gradlew testDebugUnitTest
```

## How it works

| File | Role |
|---|---|
| `CameraCore.java` | Shizuku user service. It runs as the shell user so it can open the hidden lenses, and serves Camera2 sessions to the app over AIDL (`ICameraCore`). |
| `Cam.java` | Camera controller: modes, lens plan, sessions, recording, segments, photo capture. |
| `Gl.java` | OpenGL stage for the cases the camera can't write directly: smooth-zoom crossfade, the dual-video inset, and front-camera recording (upright, unmirrored). |
| `Align.java` | Phase-correlation estimate of scale and shift between two lenses, used at a smooth-zoom handoff. |
| `Mp4Join.java` | Joins recorded parts into one MP4 with MediaExtractor and MediaMuxer. |
| `MainActivity.java` | UI. |
| `NightCapture`, `Portrait`, `Pro`, `UltraRes`, `TiltShift`, `LongExposure`, `Stitch`, `PanoramaActivity`, `ScanActivity` | Individual modes. |

Camera IDs on this phone: `0` main, `1` front, `2` ultrawide (hidden), `3` telephoto (hidden), `4` combined logical camera (30 fps only).

## Known limits

- **No electronic stabilization at 4K60:** the lenses declare electronic stabilization only up to 4K30 (main) and 1080p60 (ultrawide, telephoto), and the camera service crashes above that. 4K60 clips use optical stabilization only.
- **Camera switch gap:** each mid-clip camera switch leaves a gap of about 0.1 s.
- **Smooth zoom handoff:** the recording still cuts at the lens change; only the preview crossfades.
- **Mid-clip limits:** you can't turn dual video on or off during a clip, or switch cameras during a timelapse.
- **Simultaneous cameras:** the phone runs at most two at once, and two 4K60 streams drop to about 34 fps.
- **Main sensor resolution:** the 50 MP main sensor gives at most 12 MP (4096x3072) to apps.
- **Heat:** long sessions heat the phone. Close Ccam when you're done.
