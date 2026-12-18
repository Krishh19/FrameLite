# FrameLite v1.1.1

**Package:** `com.framelite.recorder` · **Version:** `1.1.1` (`versionCode = 4`) · **Platform:** Android 10–16 (`minSdk 29` → `targetSdk 36`)

FrameLite is a lightweight, high-frame-rate Android screen recorder engineered around a **Zero-Copy Hardware Video Pipeline** and a **Zero-Allocation Fixed-Point PCM Audio Mixer** to deliver smooth 60/90/120 FPS MP4 recordings with minimal memory overhead.

---

## What's New in v1.1.1

- **Full Physical Screen Bounds & Exact `VirtualDisplay` / Encoder Sizing:** `CaptureLaunchHelper.getScreenMetrics()` now reads `windowManager.maximumWindowMetrics.bounds` (and API 34+ display density) on Android 11+ (with `getRealMetrics()` on API 29), and `resolveVirtualDisplayResizeBounds()` prevents Android 14+ `onCapturedContentResize` / `DisplayListener` updates from shrinking `VirtualDisplay` away from `MediaCodec`'s 16-pixel-aligned dimensions during matching fullscreen capture.
- **Clean Output Video (Auto-Hiding Countdown Overlay):** `FloatingControlOverlay` now displays only during the pre-record countdown (`3s`/`5s`/`10s`) and is synchronously removed via `dismissFloatingOverlay()` before `createVirtualDisplay()`, keeping the pill out of output recordings and reducing per-frame SurfaceFlinger compositing overhead.
- **Native System UI Notification Chronometer & Zero 1s Wakeups:** Ongoing recording notifications use `.setUsesChronometer(true)` with `setWhen(nowWallMs - elapsedActiveMs)` while recording (and freeze cleanly while paused with explicit idempotent `ACTION_PAUSE` / `ACTION_RESUME` actions), eliminating the 1-second background service wakeup loop in favor of adaptive `StatFs` storage checks (`45s` / `15s` / `5s`).
- **Optional Shake-to-Stop Convenience Control:** Added an opt-in **Shake to Stop Recording** switch (`shakeToStop`, default off) backed by `Sensor.TYPE_ACCELEROMETER` at `SensorManager.SENSOR_DELAY_NORMAL` with a zero-allocation `ShakeDetector` and immediate listener unregistration on stop/destroy.

---

## Earlier in v1.1.0

- **Async `MediaCodec` Video Pipeline:** Migrated `VideoEncoderEngine` to `MediaCodec.Callback` on a dedicated high-priority `HandlerThread` (`FrameLite-VideoEnc`) with zero hot-loop allocations and deterministic pause-safe EOS draining (`CountDownLatch`).
- **HEVC Auto-Bitrate Scaling & Frame Pacing Modes (`Strict CFR` / `Battery VFR`):** Automatically scales H.265 HEVC `Auto` bitrate down by 25% while keeping manual overrides and H.264 fallback unscaled; omits `KEY_LATENCY = 0` on `720p 30 FPS` Battery Saver and adds persisted `FramePacingMode` (`AUTO`, `STRICT_CFR`, `BATTERY_VFR`) switching between `1_000_000L / fps` µs and `100_000L` µs static-screen repeat intervals.
- **Thermal, Low-Battery & Adaptive Storage Safety Guards:**
  - `PowerManager.OnThermalStatusChangedListener` steps bitrate down by 30% (2 Mbps floor) at `THERMAL_STATUS_SEVERE+`, indicates throttle via an amber ring on the floating dot, and restores the encoder's active initial bitrate after a 15-second cooldown.
  - `ACTION_BATTERY_CHANGED` guard cleanly stops and finalizes active captures at `<= 3%` unplugged battery (with a dedicated alert notification + toast so the MP4 `moov` atom never corrupts).
  - Adaptive `StatFs` storage polling (`t=0`, `45s` >2 GB / `15s` 500 MB–2 GB / `5s` <500 MB) auto-finalizes cleanly below `150 MB`.
- **LTPO Dot-Only Minimized Pill & Q8 Audio Fast-Path:** Minimized floating pill switches to status-dot-only (`126x126` / `36dp`) and suppresses idle UI invalidations; `ZeroAllocAudioMixer` adds a zero-alloc single-source / muted-mic direct `ByteBuffer` fast-path.
- **Android 14–16 Capture Resize, Rotation & Audio Resilience:** Supports API 34+ `MediaProjection.Callback` aspect-fitted `16px`-aligned `VirtualDisplay` resize & visibility transitions, `AUTO` orientation `DisplayListener` rotation handling, `AudioDeviceCallback` Bluetooth route recovery with 48 kHz silent fallback, unified `±40 ms` A/V drift correction in `AudioPtsTracker`, and pause-gated blocked internal audio hints (`allowAudioPlaybackCapture="false"`).

---

## Release Highlights

- **Zero-Copy 60 / 90 / 120 FPS Video Capture:** Streams `VirtualDisplay` directly into hardware `MediaCodec` (`COLOR_FormatSurface`) via async `MediaCodec.Callback`, with `KEY_REPEAT_PREVIOUS_FRAME_AFTER` pacing (`Strict CFR` or `Battery VFR`) and automatic 16-pixel macroblock alignment. Supports **H.264 AVC** (default) and **H.265 HEVC** with 0.75x Auto-bitrate scaling and automatic AVC fallback.
- **Device-Gated High Refresh Rate & Orientation Lock:** Quality presets (`1080p 60/90/120 FPS`, `720p 60 FPS`, `720p 30 FPS Battery Saver`) dynamically gate 90/120 FPS on both `Display.supportedModes` and hardware `VideoCapabilities.areSizeAndRateSupported`. Includes `Auto` (with live rotation resize), `Portrait`, and `Landscape` orientation lock and explicit bitrate selection (`Auto`, `5`–`24 Mbps`).
- **Zero-Allocation Dual Audio Mixer:** Captures microphone (`VOICE_COMMUNICATION` with hardware AEC) and internal system audio (`AudioPlaybackCaptureConfiguration` with `READ_NON_BLOCKING` + silent pacing) using pre-allocated `ShortArray` buffers, single-source fast-path bypass, Q8 fixed-point `Int32` mixing clamped to `[-32768, 32767]`, Bluetooth route recovery, and `±40 ms` drift compensation.
- **Ultra-Light Native Floating Control Pill & Invisible Quick Settings Tile:** Built exclusively with native Android `View` widgets (`WindowManager` overlay) featuring pause/resume, live mic mute, stop/cancel, countdown display, drag edge-snap, 3s idle auto-dim, thermal ring indicator, and dot-only minimize, alongside a **Quick Settings Tile** (`FrameLiteTileService` → transparent `QuickStartActivity` trampoline).
- **Scoped Storage & Lossless In-App Video Trimmer:** Streams MP4 directly to `Movies/FrameLite` via `MediaStore` `ParcelFileDescriptor` (`IS_PENDING = 1` → `0`), persists settings via `RecorderPreferences`, lists saved recordings without `Bitmap` thumbnail decoding (Play / Trim / Share / Delete), and includes a keyframe-aligned lossless MP4 trimmer (`MediaExtractor` + `MediaMuxer`) producing `_trimmed.mp4` clips.

---

## Architecture & SDK Compliance

| Component | Specification |
| :--- | :--- |
| **Build & Toolchain** | AGP `9.0.1` (built-in Kotlin `2.2.21`), Gradle `9.3.1`, R8 minification & resource shrinking enabled on release |
| **Video Pipeline** | `VirtualDisplay` → `MediaCodec` (`COLOR_FormatSurface`, async `MediaCodec.Callback` on `FrameLite-VideoEnc`) → `MuxerSyncController` → `MediaMuxer` (`MPEG_4` FD); zero `ImageReader`/`Bitmap`/`PixelCopy`/`MediaRecorder` frame reads |
| **Audio Pipeline** | Pre-allocated `ShortArray(1024)` buffers (`~8 KB`), `ByteOrder.LITTLE_ENDIAN` direct `putShort`, sample-anchored `AudioPtsTracker` (`±40 ms` drift guard), zero hot-loop heap allocations |
| **Android 14–16 Lifecycle** | Typed foreground service (`mediaProjection \| microphone`), single-use `MediaProjection` consent, `MediaProjection.Callback` resize/visibility + `DisplayListener`, thermal & low-battery guards, immediate `MainActivity.finish()` and `QuickStartActivity` trampoline exit |

---

## Permissions

- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_MICROPHONE` — Typed foreground capture service compliance on Android 14+.
- `RECORD_AUDIO` *(optional hardware mic)* — Required for microphone and internal `AudioPlaybackCapture`; gracefully degrades to muted video-only if denied.
- `POST_NOTIFICATIONS` *(Android 13+)* — Displays ongoing recording controls (`Pause/Resume`, `Mute/Unmute Mic`, `Stop/Cancel`) and safety alerts.
- `SYSTEM_ALERT_WINDOW` *(optional)* — Displays the native floating control bubble over other apps.
- `BIND_QUICK_SETTINGS_TILE` — Exposes the FrameLite Quick Settings tile.

---

## Artifacts & SHA-256 Checksums

- **Release APK (R8-minified, APK Signature Scheme v2):** `release/FrameLite-v1.1.1-signed.apk` (`1,867,912` bytes)
- **Debug APK (unminified, debug-signed):** `app/build/outputs/apk/debug/app-debug.apk` (`14,729,485` bytes)
- **Signing Certificate (`CN=FrameLite, OU=Mobile, O=FrameLite, L=Local, ST=NA, C=US`, RSA 2048):**
  - Certificate SHA-256: `3db68e332338527028ee73db98be888629b0faa71da9c5a077614435b3b29e51`

```text
c6214efc6e35566e4bca6a122ca89cc3dfd3b1c33af11e06a40e77a05ce2dc2a  FrameLite-v1.1.1-signed.apk
4914e37ee016da2dfd07e80ffbcc6e0cbc4aed22e1a98f37fe81d6b1fb2282ac  app-debug.apk
```
