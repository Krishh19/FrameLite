# FrameLite

Lightweight, high-frame-rate Android screen recorder engineered around a **Zero-Copy Hardware Video Pipeline** and a **Zero-Allocation Fixed-Point PCM Audio Mixer** to capture smooth **60 / 90 / 120 FPS** MP4 recordings while keeping process memory strictly under **50 MB RAM**.

![Platform](https://img.shields.io/badge/Platform-Android%2010%E2%80%9316%20(API%2029%E2%80%9336)-3DDC84?style=flat-square&logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-2.2%20%7C%20AGP%209.0.1-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![License](https://img.shields.io/badge/License-MIT-blue?style=flat-square)
![Release](https://img.shields.io/badge/Release-v1.1.1-brightgreen?style=flat-square)

---

## Highlights & Key Features

- **Zero-Copy 60 / 90 / 120 FPS Hardware Video Pipeline**
  - Streams `VirtualDisplay` directly into async hardware `MediaCodec` (`COLOR_FormatSurface` + `MediaCodec.Callback`) with zero CPU pixel copies.
  - Supports **H.264 AVC** (default) and **H.265 HEVC** (with **25% Auto-bitrate scaling** and automatic fallback to unscaled AVC).
  - Supports configurable **Frame Pacing** (`Auto`, `Strict CFR`, `Battery VFR`) via `KEY_REPEAT_PREVIOUS_FRAME_AFTER` (`1_000_000L / fps` µs CFR or `100_000L` µs VFR) and preset-aware `KEY_LATENCY = 0` (`>= 60 FPS` on API 30+).
  - Quality presets (`1080p 60/90/120 FPS`, `720p 60 FPS`, `720p 30 FPS Battery Saver`) plus explicit bitrate overrides (`Auto`, `5`–`24 Mbps`), automatic **16-pixel macroblock alignment** (`dimension and 15.inv()`) using full physical display bounds (`maximumWindowMetrics` on API 30+, `getRealMetrics` on API 29), exact `VirtualDisplay` ↔ `MediaCodec` resize matching (`resolveVirtualDisplayResizeBounds`), Android 14+ single-app `MediaProjection.Callback` aspect-fitted resize/visibility handling, and `Auto` orientation mid-recording rotation updates. High refresh rates (`90` / `120 FPS`) are dynamically gated on both `Display.supportedModes` and hardware `VideoCapabilities.areSizeAndRateSupported()`.
- **Zero-Allocation Q8 Dual-Audio Mixer**
  - Captures internal system audio (`AudioPlaybackCaptureConfiguration` for media, games, and unknown usage) and microphone (`VOICE_COMMUNICATION` with hardware Acoustic Echo Cancellation) at `48 kHz` mono PCM → `AAC-LC` (`128 kbps`).
  - Pre-allocates `ShortArray(1024)` buffers (`~8 KB` total) for the entire session and writes PCM directly into `MediaCodec` `ByteBuffer`s (`ByteOrder.LITTLE_ENDIAN` `putShort`), with a zero-alloc single-source / muted-mic direct fast-path.
  - Performs in-place Q8 fixed-point `Int32` mixing (`(sample * gainQ8) shr 8`) clamped to `[-32768, 32767]` with independent **0%–150%** Microphone and System Audio gain sliders.
  - Supports live **Mic Mute / Unmute** without stalling the 48 kHz clock, `AudioDeviceCallback` Bluetooth route-switch resilience with silent fallback, unified `±40 ms` A/V drift correction, and a non-intrusive one-shot blocked internal audio hint.
- **Auto-Hiding Countdown Overlay & Native Notification Controls**
  - Built programmatically with native Android `View` widgets inside `WindowManager` (`TYPE_APPLICATION_OVERLAY`) — zero Compose, WebView, or Lottie overhead.
  - Displays during the pre-record countdown (`3s`/`5s`/`10s`) with tap-to-cancel, then removes itself synchronously before `createVirtualDisplay()` so the pill never appears in recorded output videos and adds zero SurfaceFlinger compositing overhead during capture.
  - Active recording controls (`Pause` / `Resume`, live `Mute Mic` / `Unmute Mic`, `Stop`) run inside the ongoing **Foreground Service Notification** using Android's native **chronometer** (`setUsesChronometer(true)` + `setWhen(...)`) with zero 1-second background app wakeups, plus optional **Shake to Stop** (`SensorManager.SENSOR_DELAY_NORMAL`, unregistered immediately on stop).
- **Quick Settings Tile & Capture Workflow Controls**
  - `FrameLiteTileService` provides an active Android Quick Settings tile that launches the transparent, no-UI `QuickStartActivity` trampoline (`Theme.FrameLite.Transparent`, `singleInstance`, `excludeFromRecents`) so tapping the tile prompts `MediaProjection` consent directly over your game without flashing `MainActivity` or showing window transitions.
  - Pre-capture **Countdown** (`Off`, `3s`, `5s`, `10s`) cleanly aborts without leaving empty MP4 files if cancelled.
  - **Orientation Lock** (`Auto`, `Portrait`, `Landscape`) swaps capture dimensions prior to preset scaling and alignment.
  - **Pause & Resume** detaches `VirtualDisplay.setSurface(null)` while paused, triggers `requestSyncFrame()` for an immediate IDR keyframe on resume, and keeps A/V aligned via a shared pause-compensated `MonotonicPtsClock`.
- **Lossless Keyframe-Aligned Video Trimmer**
  - Built-in MP4 trimmer (`LosslessVideoTrimmer`) powered by `MediaExtractor` + `MediaMuxer` — zero decoding, zero re-encoding, and zero FFmpeg binaries.
  - Seeks to `SEEK_TO_PREVIOUS_SYNC`, copies interleaved video/audio packets up to the end marker, re-anchors PTS to `0`, preserves `KEY_ROTATION`, and writes `<name>_trimmed.mp4` into `Movies/FrameLite`.
- **Scoped Storage Streaming & Hardware Safety Guards**
  - Streams MP4 packets directly to a pending `MediaStore` `ParcelFileDescriptor` in `Movies/FrameLite` (`IS_PENDING = 1` during capture → `0` on completion) — zero post-recording file copy spikes.
  - Persists user settings via `RecorderPreferences` and lists recordings via `MediaStoreRecordingsLoader` without decoding `Bitmap` thumbnails (`Play`, `Trim`, `Share`, `Delete`).
  - Enforces **lock-screen auto-stop** (`Intent.ACTION_SCREEN_OFF`), **thermal bitrate throttling** (`PowerManager.OnThermalStatusChangedListener` 30% step-down with 15s cooldown restore), **low-battery safe finalization** (`<= 3%` unplugged), and an adaptive **< 150 MB free-storage guard** (`StatFs` every `45s / 15s / 5s`) so recordings finalize cleanly without MP4 `moov` atom corruption.

---

## Architecture

### Zero-Copy Video Pipeline

```mermaid
flowchart LR
    A["Android Display Compositor"] -->|"GPU gralloc buffers (0 CPU copies)"| B["VirtualDisplay"]
    B --> C["MediaCodec Input Surface (COLOR_FormatSurface)"]
    C -->|"Hardware H.264 / HEVC DSP"| D["VideoEncoderEngine Drain Thread"]
    D -->|"MonotonicPtsClock normalized PTS"| E["MuxerSyncController"]
    E --> F["MediaMuxer (MPEG-4)"]
    F -->|"IS_PENDING = 1 -> 0"| G["MediaStore ParcelFileDescriptor (Movies/FrameLite)"]
```

### Zero-Allocation Audio Mixing Pipeline

```mermaid
flowchart LR
    M["Mic: AudioRecord (VOICE_COMMUNICATION / Blocking Clock)"] -->|"primaryBuf: ShortArray(1024)"| Q["Q8 Int32 In-Place Mixer (clamped to -32768..32767)"]
    S["Internal: AudioPlaybackCapture (READ_NON_BLOCKING + Silent Pacing)"] -->|"secondaryBuf: ShortArray(1024)"| Q
    Q -->|"mixBuf: ShortArray(1024)"| B["MediaCodec ByteBuffer (LITTLE_ENDIAN putShort)"]
    B -->|"AAC-LC 48 kHz + AudioPtsTracker"| X["MuxerSyncController"]
```

### Engineering Guardrails

| Constraint | Implementation in FrameLite |
| :--- | :--- |
| **Zero-Copy Video Only** | Never uses `ImageReader`, `Bitmap`, `PixelCopy`, `Canvas` frame reads, `glReadPixels`, or `MediaRecorder`. `VirtualDisplay` writes directly to `MediaCodec.createInputSurface()`. |
| **Zero Hot-Loop Allocations** | `VideoEncoderEngine` async `MediaCodec.Callback`, `ZeroAllocAudioMixer`, and `MuxerSyncController` (post-start) allocate zero heap arrays/lists/wrappers per frame or chunk. |
| **Native View Overlay** | `FloatingControlOverlay` uses lightweight programmatic native Android `View`s only — never Compose, WebView, or Lottie. |
| **Single-Use `MediaProjection`** | Consent `Intent` tokens are never cached or reused across sessions; `MediaProjection.Callback` is always registered before `createVirtualDisplay()`. |
| **Lean Activity Lifecycle** | `MainActivity` calls `finish()` immediately after launching `ScreenRecordService`, and `QuickStartActivity` runs as an invisible `Theme.FrameLite.Transparent` tile trampoline with suppressed transitions so Android keeps UI memory reclaimed during recording. |
| **Typed Foreground Service & Scoped Storage** | Declares `mediaProjection\|microphone` in `AndroidManifest.xml`, matches runtime `ServiceCompat.startForeground()` flags to granted permissions, and streams to a `MediaStore` `ParcelFileDescriptor`. |

---

## Quick Usage Guide

### 1. Permissions

| Permission | Purpose | Behavior if Denied |
| :--- | :--- | :--- |
| **Screen Capture Consent** (`MediaProjection`) | Captures display frames and internal playback audio via a single-use system prompt per session. | Recording cancels cleanly without starting the service. |
| **`RECORD_AUDIO`** *(Optional)* | Required by Android for both microphone capture and `AudioPlaybackCapture`. | Gracefully degrades to muted video-only (`AudioCaptureMode.NONE`). |
| **`POST_NOTIFICATIONS`** *(Android 13+)* | Displays the ongoing notification with `Pause/Resume`, `Mute/Unmute Mic`, and `Stop` actions. | Recording still works; ongoing notification controls are hidden. |
| **`SYSTEM_ALERT_WINDOW`** *(Optional)* | Shows the native countdown overlay bubble over other apps before capture starts (auto-hides when recording begins). | Recording still works via notification and Quick Settings controls. |

### 2. Quick Settings Tile Workflow (Recommended for Gaming)

1. Open **FrameLite** once to choose your preset (e.g., `1080p 60 FPS` or device-supported `90/120 FPS`), codec (`H.264 AVC` or `H.265 HEVC`), orientation lock, audio mode, gain levels, optional countdown (`3s`/`5s`/`10s`), and optional **Shake to Stop**. Settings are saved automatically.
2. Grant **Floating Bubble Permission** if you want the pre-record countdown bubble over other apps before capture begins.
3. Add the **FrameLite** tile to your Android Quick Settings panel.
4. Launch your game, swipe down Quick Settings, and tap **FrameLite** to open the invisible `QuickStartActivity` consent trampoline directly over the game without leaving it or flashing `MainActivity`. Once you accept screen capture, `QuickStartActivity` exits immediately without animation so the game keeps maximum RAM.
5. During capture:
   - The countdown bubble auto-hides before frame 0 so your recording stays completely clean.
   - Use the ongoing **notification** controls (`Pause` / `Resume`, `Mute Mic` / `Unmute Mic`, `Stop`), the **Quick Settings tile**, optional **Shake to Stop**, or lock the screen (`ACTION_SCREEN_OFF`) to control or finalize the MP4 cleanly.

### 3. Where Recordings Are Saved

Recordings stream directly into **Shared Storage** under:

```text
Movies/FrameLite/
├── FrameLite_20261217_214500_60fps.mp4
└── FrameLite_20261217_214500_60fps_trimmed.mp4
```

You can **Play**, **Trim** (recordings ≥ 2 seconds), **Share**, or **Delete** clips directly from the **Saved Recordings** list in `MainActivity`.

---

## Project Structure

```text
FrameLite/
├── .github/
│   ├── ISSUE_TEMPLATE/
│   │   ├── bug_report.md
│   │   └── feature_request.md
│   ├── PULL_REQUEST_TEMPLATE.md
│   └── copilot-instructions.md
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/com/framelite/recorder/
│       │   │   ├── engine/
│       │   │   │   ├── MuxerSyncController.kt      # Pause-compensated MonotonicPtsClock & MediaMuxer sync
│       │   │   │   ├── VideoEncoderEngine.kt       # Zero-copy MediaCodec surface encoder + FPS capability probe
│       │   │   │   └── ZeroAllocAudioMixer.kt      # Pre-allocated Q8 dual-audio PCM mixer & AudioPtsTracker
│       │   │   ├── model/
│       │   │   │   ├── RecordingConfig.kt          # Presets (60/90/120 FPS), bitrate, orientation & 16px alignment
│       │   │   │   ├── RecordingState.kt           # Idle, Countdown, Recording, Paused, Stopping, Error
│       │   │   │   └── SavedRecording.kt           # MediaStore metadata & formatting helpers
│       │   │   ├── overlay/
│       │   │   │   └── FloatingControlOverlay.kt   # Native View pill: edge-snap, auto-dim, minimize, mic mute
│       │   │   ├── service/
│       │   │   │   ├── FrameLiteTileService.kt     # Android Quick Settings TileService
│       │   │   │   └── ScreenRecordService.kt      # Typed FGS lifecycle, VirtualDisplay, screen-off & <150MB guard
│       │   │   └── ui/
│       │   │       ├── CaptureLaunchHelper.kt      # Shared display metrics, FPS probe, config & permission checks
│       │   │       ├── LosslessVideoTrimmer.kt     # Keyframe-aligned MediaExtractor + MediaMuxer trimmer
│       │   │       ├── MainActivity.kt             # ViewBinding config UI, recordings list & trim dialog
│       │   │       ├── MediaStoreRecordingsLoader.kt
│       │   │       ├── QuickStartActivity.kt       # Transparent no-UI Quick Settings tile consent trampoline
│       │   │       └── RecorderPreferences.kt      # SharedPreferences persistence (framelite_prefs)
│       │   └── res/
│       │       ├── layout/
│       │       │   ├── activity_main.xml
│       │       │   ├── dialog_trim_recording.xml
│       │       │   └── item_recording.xml
│       │       └── values/
│       │           ├── strings.xml
│       │           └── themes.xml
│       └── test/java/com/framelite/recorder/
│           ├── engine/
│           │   ├── MonotonicPtsClockTest.kt
│           │   ├── VideoEncoderPolicyTest.kt
│           │   └── ZeroAllocAudioMixerTest.kt
│           ├── model/
│           │   ├── RecordingConfigTest.kt
│           │   ├── RecordingStateTest.kt
│           │   └── SavedRecordingTest.kt
│           ├── service/
│           │   └── ServiceSafetyGuardsTest.kt
│           └── ui/
│               ├── CaptureResizeTest.kt
│               ├── LosslessVideoTrimmerTest.kt
│               └── RecorderPreferencesTest.kt
├── gradle/
│   ├── libs.versions.toml
│   └── wrapper/
│       ├── gradle-wrapper.jar
│       └── gradle-wrapper.properties
├── release/
│   └── SHA256SUMS.txt
├── .cursorrules
├── .gitignore
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradlew
├── gradlew.bat
├── keystore.properties.example
├── CLAUDE.md
├── CONTRIBUTING.md
├── LICENSE
├── PRD.md
├── README.md
└── RELEASE_NOTES.md
```

---

## Build, Signing & Verification

### Prerequisites

- **JDK 17+** (Java 17 bytecode compatibility; verified with JDK 21)
- **Android SDK** with Platform API 36 (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 29`)
- **Gradle Wrapper `9.3.1`** & **Android Gradle Plugin `9.0.1`** (uses AGP built-in Kotlin `2.2.21`)

### Local Commands

> On Windows PowerShell / CMD, replace `./gradlew` with `.\gradlew.bat`.

```bash
# Run all 84 JVM unit tests (model, engine math/clocks, resize, service guards, trimmer & prefs)
./gradlew testDebugUnitTest

# Build unminified debug APK (app/build/outputs/apk/debug/app-debug.apk)
./gradlew assembleDebug

# Run Android Lint checks
./gradlew lintDebug
```

All **84 / 84** JVM unit tests across 10 test files pass (`RecordingConfigTest`, `ZeroAllocAudioMixerTest`, `MonotonicPtsClockTest`, `VideoEncoderPolicyTest`, `ServiceSafetyGuardsTest`, `CaptureResizeTest`, `LosslessVideoTrimmerTest`, `RecorderPreferencesTest`, `SavedRecordingTest`, `RecordingStateTest`).

### Signed Release Build

`app/build.gradle.kts` enables R8 minification (`isMinifyEnabled = true`) and resource shrinking (`isShrinkResources = true`), and reads signing credentials from a gitignored `keystore.properties` file at the repository root:

```bash
cp keystore.properties.example keystore.properties
# Edit keystore.properties with your JKS/PKCS12 path, alias, and passwords
./gradlew assembleRelease
```

The signed APK is output to `app/build/outputs/apk/release/app-release.apk`. Never commit `keystore.properties`, `keystore/`, or `*.jks`/`*.p12` files.

### Prebuilt Release Download & SHA-256 Verification

Download the signed v1.1.1 APK (`FrameLite-v1.1.1-signed.apk`, `1,867,912` bytes) from the [v1.1.1 GitHub Release](https://github.com/Krishh19/FrameLite/releases/tag/v1.1.1) and verify its integrity against [`release/SHA256SUMS.txt`](release/SHA256SUMS.txt):

```text
c6214efc6e35566e4bca6a122ca89cc3dfd3b1c33af11e06a40e77a05ce2dc2a  FrameLite-v1.1.1-signed.apk
4914e37ee016da2dfd07e80ffbcc6e0cbc4aed22e1a98f37fe81d6b1fb2282ac  app-debug.apk
```

```bash
# Linux / macOS
sha256sum -c release/SHA256SUMS.txt --ignore-missing

# Windows PowerShell
Get-FileHash .\FrameLite-v1.1.1-signed.apk -Algorithm SHA256

# Optional APK Signature Scheme v2 certificate verification (Android SDK build-tools)
apksigner verify --verbose --print-certs FrameLite-v1.1.1-signed.apk
# Expected signer cert SHA-256: 3db68e332338527028ee73db98be888629b0faa71da9c5a077614435b3b29e51
```

---

## Contributing & License

- Contributions are welcome! Please read the [Contributing Guide](CONTRIBUTING.md) before opening a pull request — all PRs must adhere to FrameLite's zero-copy video, zero-allocation audio, and low-RAM architectural rules.
- Licensed under the [MIT License](LICENSE) (`Copyright (c) 2026 Krishh19`).
