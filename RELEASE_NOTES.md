# FrameLite v1.0.0

**Package:** `com.framelite.recorder` · **Version:** `1.0.0` (`versionCode = 1`) · **Platform:** Android 10–16 (`minSdk 29` → `targetSdk 36`)

FrameLite is a lightweight, high-frame-rate Android screen recorder engineered around a **Zero-Copy Hardware Video Pipeline** and a **Zero-Allocation Fixed-Point PCM Audio Mixer** to deliver smooth 60/90/120 FPS MP4 recordings with minimal memory overhead.

---

## Release Highlights

- **Zero-Copy 60 / 90 / 120 FPS Video Capture:** Streams `VirtualDisplay` directly into hardware `MediaCodec` (`COLOR_FormatSurface`) with `KEY_REPEAT_PREVIOUS_FRAME_AFTER` constant-frame-rate pacing and automatic 16-pixel macroblock alignment. Supports **H.264 AVC** (default) and **H.265 HEVC** with automatic AVC fallback when hardware HEVC is unavailable.
- **Device-Gated High Refresh Rate & Orientation Lock:** Quality presets (`1080p 60/90/120 FPS`, `720p 60 FPS`, `720p 30 FPS Battery Saver`) dynamically gate 90/120 FPS on both `Display.supportedModes` and hardware `VideoCapabilities.areSizeAndRateSupported`. Includes `Auto`, `Portrait`, and `Landscape` orientation lock and explicit bitrate selection (`Auto`, `5`–`24 Mbps`).
- **Zero-Allocation Dual Audio Mixer:** Captures microphone (`VOICE_COMMUNICATION` with hardware AEC) and internal system audio (`AudioPlaybackCaptureConfiguration` with `READ_NON_BLOCKING` + silent pacing) using pre-allocated `ShortArray` buffers and Q8 fixed-point `Int32` mixing clamped to `[-32768, 32767]`. Supports independent **0%–150%** Mic and System Audio gain sliders plus live **Mic Mute/Unmute** from the overlay and notification without stalling the audio clock.
- **Ultra-Light Native Floating Control Pill & Quick Settings Tile:** Built exclusively with native Android `View` widgets (`WindowManager` overlay) featuring pause/resume, live mic mute, stop/cancel, countdown display, drag edge-snap, 3s idle auto-dim, and tap-to-minimize, alongside a **Quick Settings Tile** (`FrameLiteTileService`) for one-tap launch or stop.
- **Countdown, Pause/Resume & Safety Guards:** Pre-capture countdown (`Off`, `3s`, `5s`, `10s`) with zero empty files created on cancel, pause-compensated monotonic timestamps (`MonotonicPtsClock`), automatic lock-screen (`ACTION_SCREEN_OFF`) stop/finalization, and a **< 150 MB** free-storage auto-finalize guard.
- **Scoped Storage & Lossless In-App Video Trimmer:** Streams MP4 directly to `Movies/FrameLite` via `MediaStore` `ParcelFileDescriptor` (`IS_PENDING = 1` → `0`), persists settings via `RecorderPreferences`, lists saved recordings without `Bitmap` thumbnail decoding (Play / Trim / Share / Delete), and includes a keyframe-aligned lossless MP4 trimmer (`MediaExtractor` + `MediaMuxer`) producing `_trimmed.mp4` clips.

---

## Architecture & SDK Compliance

| Component | Specification |
| :--- | :--- |
| **Build & Toolchain** | AGP `9.0.1` (built-in Kotlin `2.2.21`), Gradle `9.3.1`, R8 minification & resource shrinking enabled on release |
| **Video Pipeline** | `VirtualDisplay` → `MediaCodec` (`COLOR_FormatSurface`) → `MuxerSyncController` → `MediaMuxer` (`MPEG_4` FD); zero `ImageReader`/`Bitmap`/`PixelCopy`/`MediaRecorder` frame reads |
| **Audio Pipeline** | Pre-allocated `ShortArray(1024)` buffers (`~6 KB`), `ByteOrder.LITTLE_ENDIAN` direct `putShort`, sample-anchored `AudioPtsTracker`, zero hot-loop heap allocations |
| **Android 14–16 Lifecycle** | Typed foreground service (`mediaProjection \| microphone`), single-use `MediaProjection` consent, `MediaProjection.Callback` registered prior to `createVirtualDisplay()`, immediate `MainActivity.finish()` upon capture start |

---

## Permissions

- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_MICROPHONE` — Typed foreground capture service compliance on Android 14+.
- `RECORD_AUDIO` *(optional hardware mic)* — Required for microphone and internal `AudioPlaybackCapture`; gracefully degrades to muted video-only if denied.
- `POST_NOTIFICATIONS` *(Android 13+)* — Displays ongoing recording controls (`Pause/Resume`, `Mute/Unmute Mic`, `Stop/Cancel`).
- `SYSTEM_ALERT_WINDOW` *(optional)* — Displays the native floating control bubble over other apps.
- `BIND_QUICK_SETTINGS_TILE` — Exposes the FrameLite Quick Settings tile.

---

## Artifacts & SHA-256 Checksums

- **Release APK (R8-minified, APK Signature Scheme v2):** `release/FrameLite-v1.0.0-signed.apk` (`1,831,604` bytes)
- **Debug APK (unminified, debug-signed):** `app/build/outputs/apk/debug/app-debug.apk` (`15,700,104` bytes)
- **Signing Certificate (`CN=FrameLite, OU=Mobile, O=FrameLite, L=Local, ST=NA, C=US`, RSA 2048):**
  - Certificate SHA-256: `3db68e332338527028ee73db98be888629b0faa71da9c5a077614435b3b29e51`

```text
ba45f0eda8b4019014dcc408408af9545d63f8b45892da5b025350e88e0c77af  FrameLite-v1.0.0-signed.apk
63e5413f6baa27981c522b2ccef3a1f4394779b1686b7577d43dd40ff5828915  app-debug.apk
```
