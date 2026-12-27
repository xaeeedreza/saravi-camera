# Saravi Camera (ساروی)

Root-engineered Android flagship camera application tuned for **Samsung Galaxy A07 (`SM-A075`, Helio G99, Mali-G57 MC2, 50MP `f/1.8`, Android 15)** with full backward support for the **Galaxy A7** family (`minSdk = 26`).

## Core Architecture (Zero Stock CameraX Black-Box Defaults)
- **Root Camera2 Engine (`camera/SaraviCameraEngine.kt` & `SaraviRequestTuner.kt`):** Replaces CameraX's default `ImageCapture`/`VideoCapture` behavior directly. Overrides `EDGE_MODE`, `NOISE_REDUCTION_MODE`, custom `TONEMAP_CURVE` (Log Flat & Filmic), `CONTROL_ZOOM_RATIO` / `SCALER_CROP_REGION`, EV-bracketed burst capture, and probes hidden Samsung auxiliary IDs.
- **Full Rear & Selfie Parity (`core/LensCoordinator.kt`):** Both **Rear (50MP / 12.5MP binned)** and **Front Selfie** cameras share the exact same zoom ladder (`1x`, `2x`, `5x`, `8x` + smooth haptic wheel up to `10x` via hybrid hardware crop + GPU CAS shader magnification), Cinematic bokeh, Photographic Styles, Action Mode, Night HDR burst, and Retina screen flash.
- **OpenGL ES 3.0 Shader Pipeline (`graphics/SaraviShaders.kt`, `SaraviGlEngine.kt`):** Real-time 2D Photographic Styles (`Tone × Color` + YCbCr Skin-Tone Protection), Cinematic rack-focus bokeh (`f/1.4`–`f/16`), Portrait studio key lighting, Contrast-Adaptive Sharpening, Log Flat curve, and gyro-assisted Action stabilization feeding both preview and `MediaCodec` recorder.
- **High-Bitrate Video & Sidecar (`media/SaraviVideoRecorder.kt`):** H.264/HEVC up to `36 Mbps` on Galaxy A07 + 48kHz/192kbps stereo AAC + `.saravi.json` Cinematic focus/aperture keyframe sidecar.

## Icon Slot
Temporary adaptive vector icon lives at `app/src/main/res/drawable/ic_saravi_bg.xml` and `ic_saravi_fg.xml`. Once the glassmorphic woman portrait icon is generated, replace the launcher mipmaps (`mipmap-xxxhdpi..mdpi`) directly with zero code changes.

## Build Options
1. **GitHub Actions (zero local disk usage):** Push this repo to GitHub — `.github/workflows/build-apk.yml` outputs `Saravi-Camera-debug-apk`.
2. **Local Build on `F:` (keeps `C:` clean):** Run `scripts\build_on_f_drive.ps1` after approving local JDK 17 + Android SDK installation on `F:\SaraviAndroidToolchain`.
