# Product Requirements Document (PRD): FrameLite

| Metadata | Details |
| :--- | :--- |
| **Product Name** | **FrameLite** (`com.framelite.recorder`) |
| **Platform** | Android (Min SDK 29 / Android 10 → Compile & Target SDK 36 / Android 16) |
| **Primary Language** | Kotlin 2.x (Built-in Kotlin via Android Gradle Plugin 9.0+) |
| **Core Value Proposition** | True 60 FPS Android screen + internal/mic audio recording under a strict **< 50 MB RAM** footprint |
| **Document Version** | 1.0 (Production Architecture Blueprint) |

---

## 1. Executive Summary & Problem Statement

Most Android screen recorders suffer from two critical flaws during intensive 60 FPS capture (such as mobile gaming, UI animations, or live tutorials):
1. **High Memory Overhead (120–250+ MB RAM):** Apps that copy frames to CPU memory (`ImageReader`, `Bitmap`), run heavy UI frameworks inside floating overlays, or allocate per-frame audio buffers trigger Android's Low Memory Killer (LMK), terminating the recording mid-session.
2. **Frame Pacing Jitter & Audio Drift:** Relying on high-level `MediaRecorder` wrappers or wall-clock timestamps causes dropped frames, variable frame-rate artifacts, and gradual desynchronization between system audio and microphone commentary.

**FrameLite** solves both problems via a **Zero-Copy Hardware Video Pipeline** and a **Zero-Allocation Fixed-Point PCM Audio Mixer**, delivering smooth 60 FPS MP4 recordings while keeping total process PSS memory below **50 MB**.

---

## 2. Target Audience & User Personas

1. **Mobile Gamers & Content Creators:** Need uninterrupted 1080p 60 FPS gameplay capture with simultaneous game audio + voice commentary without sacrificing game RAM or FPS.
2. **QA Engineers & Mobile Developers:** Need crisp 60 FPS bug reproductions and gesture recordings with minimal device thermal throttling.
3. **Everyday Power Users:** Need a lightweight, instant-launch screen recorder with zero bloatware and direct gallery saving.

---

## 3. Core Functional Requirements

| ID | Feature | Priority | Technical Specification |
| :--- | :--- | :--- | :--- |
| **FR-01** | **Zero-Copy 60 FPS Video Capture** | P0 | Stream `VirtualDisplay` directly into hardware `MediaCodec` (`COLOR_FormatSurface`) at 60 FPS (`H.264 AVC` default, optional `HEVC`). |
| **FR-02** | **Static-Screen Constant Frame Rate** | P0 | Configure `KEY_REPEAT_PREVIOUS_FRAME_AFTER = 16_666` µs so the hardware encoder maintains 60 FPS even when screen pixels do not redraw. |
| **FR-03** | **Zero-Alloc Dual Audio Mixing** | P0 | Mix internal system audio (`AudioPlaybackCaptureConfiguration`) and microphone (`VOICE_COMMUNICATION` with hardware AEC) in-place using pre-allocated `ShortArray` buffers and Q8 `Int32` math. |
| **FR-04** | **Pause & Resume Recording** | P1 | Gate video/audio buffer submission while paused and subtract cumulative pause duration from monotonic timestamps (`System.nanoTime()`) to prevent timeline jumps. |
| **FR-05** | **Ultra-Light Floating Control Bubble** | P1 | Draggable `WindowManager` overlay built exclusively with lightweight native Android `View` widgets (timer, pause/resume, stop) that auto-excludes itself or stays minimal. |
| **FR-06** | **Scoped Storage Direct Streaming** | P0 | Write MP4 packets directly to a `MediaStore.Video.Media` `ParcelFileDescriptor` (`IS_PENDING = 1` during capture, `0` on completion) — zero post-recording file copy spikes. |
| **FR-07** | **Android 14–17 Session Lifecycle** | P0 | Enforce single-use `MediaProjection` consent intents, `MediaProjection.Callback.onStop()`, status-bar chip stop handling, and lock-screen auto-stop cleanup. |
| **FR-08** | **Configurable Quality Presets** | P2 | Support 1080p60 (12 Mbps), 720p60 (8 Mbps), and Battery Saver 720p30 (5 Mbps) with automatic **16-pixel macroblock alignment**. |

---

## 4. Non-Functional Requirements (Performance & Memory Budgets)

* **NFR-01 (Memory Ceiling):** Total resident memory (PSS) during active 1080p 60 FPS + dual-audio recording MUST remain **≤ 55 MB** (target **38–48 MB**).
* **NFR-02 (Zero Recording-Loop Allocations):** `ZeroAllocAudioMixer` and `VideoEncoderEngine` drain loops MUST perform **0 heap allocations per frame/chunk** once initialized (flat GC graph in Android Studio Profiler).
* **NFR-03 (Macroblock Dimension Alignment):** Capture `width` and `height` MUST be rounded down to the nearest multiple of `16` (e.g., `1080x2400` scaled to `1072x2384` or `1080p` `1088x1920`) to prevent hardware encoder stride/padding buffer allocations and green-line artifacts.
* **NFR-04 (A/V Synchronization Accuracy):** Audio and video PTS delta MUST stay within **±15 ms** over a 60-minute continuous recording.
* **NFR-05 (Clean Background Reclaim):** `MainActivity` MUST release UI resources or finish upon starting capture so Android can reclaim Activity memory immediately.

---

## 5. System Architecture & Pipelines

### 5.1 Zero-Copy Video Pipeline
```text
[Android Display Compositor]
         │
         ▼  (Hardware GPU gralloc buffers — 0 CPU copies)
[VirtualDisplay] ──► [MediaCodec Input Surface]
                              │
                              ▼  (Dedicated Hardware H.264/HEVC DSP)
                     [MediaCodec Output Buffer]
                              │
                              ▼  (Background Drain Thread)
                     [MuxerSyncController] ──► [MediaMuxer] ──► [MediaStore MP4 FD]
```

### 5.2 Zero-Allocation Audio Mixing Pipeline
```text
[Mic: AudioRecord (Blocking Master Clock)] ──► micBuf (ShortArray[1024], 2 KB) ──┐
                                                                                 ├──► [Q8 Int32 In-Place Mixer] ──► mixBuf (2 KB) ──► [MediaCodec AAC] ──► [MuxerSyncController]
[Internal: AudioPlaybackCapture (Non-Blocking)] ──► sysBuf (ShortArray[1024], 2 KB) ┘
```

---

## 6. Android 14–17 (API 34–37) & Google Play Compliance

1. **Target SDK 36 (Android 16):** Complies with Google Play's mandatory API 36 target requirement.
2. **Typed Foreground Service:** Declares `android:foregroundServiceType="mediaProjection|microphone"` in `AndroidManifest.xml` and passes exact matching runtime flags to `ServiceCompat.startForeground()`.
3. **Single-Use Projection Consent:** `MediaProjectionManager.getMediaProjection()` is invoked once per recording session; tokens are never cached or reused.
4. **System Stop Callbacks:** Registers `MediaProjection.Callback` prior to `createVirtualDisplay()` so tapping the Android 15+ status-bar projection chip or locking the device triggers deterministic muxer finalization (`mediaMuxer.stop()` + `release()`) without corrupting the MP4 `moov` atom.
5. **Overlay FGS Restriction (Android 16+):** Foreground service start is initiated from `MainActivity` immediately upon user consent; `FloatingControlOverlay` only sends pause/resume/stop intents to an already-running service.

---

## 7. Milestones & Verification Checklist

* **Milestone 1 (Core Engine):** `ScreenRecordService`, `VideoEncoderEngine`, and `MuxerSyncController` writing valid 60 FPS MP4 files to `MediaStore`.
* **Milestone 2 (Dual Audio):** `ZeroAllocAudioMixer` mixing internal + mic audio with hardware AEC (`VOICE_COMMUNICATION`) and zero crackling when internal audio is silent.
* **Milestone 3 (Floating Overlay & Lifecycle):** `FloatingControlOverlay` with pause/resume, timer, and full recovery on status-bar stop / screen lock.
* **QA Verification:**
  * Run Android Studio **Memory Profiler** for 10 minutes at 1080p60: verify flat Java/Kotlin heap (< 15 MB) and total PSS < 50 MB.
  * Inspect output MP4 with `ffprobe`: verify constant 60 fps (`r_frame_rate=60/1`), `yuv420p` hardware profile, and `48000 Hz` AAC stereo/mono track.
