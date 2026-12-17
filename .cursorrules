# FrameLite — AI IDE Engineering Rules & Architectural Guardrails

You are working on **FrameLite** (`com.framelite.recorder`), a high-performance, low-memory (< 50 MB RAM) 60 FPS Android screen recorder built in Kotlin.

## CRITICAL ARCHITECTURAL CONSTRAINTS (DO NOT VIOLATE)

1. **ZERO-COPY VIDEO ONLY:**
   - **NEVER** use `ImageReader`, `Bitmap`, `PixelCopy`, `Canvas` frame reads, or OpenGL `glReadPixels` to capture the screen.
   - **ALWAYS** route `VirtualDisplay` directly into `MediaCodec.createInputSurface()` (`COLOR_FormatSurface`).
   - **NEVER** replace `MediaCodec` + `MediaMuxer` with `MediaRecorder` (we require fine-grained pause/resume timestamp normalization, `KEY_REPEAT_PREVIOUS_FRAME_AFTER`, and synchronized dual-audio mixing).

2. **ZERO-ALLOCATION AUDIO MIXING:**
   - **NEVER** allocate `ByteArray`, `ShortArray`, `FloatArray`, or `List` objects inside `ZeroAllocAudioMixer` or `VideoEncoderEngine` capture/drain loops.
   - **ALWAYS** reuse pre-allocated primitive `ShortArray` buffers and perform Q8 fixed-point `Int32` arithmetic (`(sample * gainQ8) shr 8`) clamped to `[-32768, 32767]`.
   - **ALWAYS** use the microphone `AudioRecord` (blocking read) as the master clock and read internal `AudioPlaybackCapture` with `AudioRecord.READ_NON_BLOCKING` so silent screens or blocked apps never deadlock the audio thread.

3. **LOW-MEMORY UI & OVERLAY DISCIPLINE:**
   - **NEVER** use Jetpack Compose, WebView, or Lottie animations inside `FloatingControlOverlay` (`WindowManager` overlay). Keep the overlay built with lightweight programmatic native Android `View` widgets so background recording RAM stays under 50 MB.
   - Keep `MainActivity` lean; once recording starts, the user leaves `MainActivity` and only `ScreenRecordService` remains active in memory.

4. **MODERN 2026 ANDROID SDK & BUILD RULES (API 29 – API 36):**
   - **AGP 9.0+ Built-in Kotlin:** Do **NOT** add `id("org.jetbrains.kotlin.android")` to `build.gradle.kts` — AGP 9.0+ includes built-in Kotlin support by default.
   - **Target SDK 36 (Android 16):** Maintain `compileSdk = 36`, `targetSdk = 36`, `minSdk = 29`.
   - **Single-Use `MediaProjection`:** Never store or reuse `resultData: Intent` across recordings. Every session must request a fresh `MediaProjectionManager.createScreenCaptureIntent()`.
   - **Mandatory Callback Registration:** Always call `mediaProjection.registerCallback(callback, handler)` **before** calling `mediaProjection.createVirtualDisplay(...)`.
   - **Typed Foreground Service:** Always pass `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` (or `or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE` when mic is enabled) to `ServiceCompat.startForeground(...)`.
   - **Scoped Storage Direct FileDescriptor:** Write output MP4 directly to a `MediaStore` pending `ParcelFileDescriptor` passed into `MediaMuxer(fd, OutputFormat.MUXER_OUTPUT_MPEG_4)`. Never write to deprecated `Environment.getExternalStorageDirectory()` or copy multi-gigabyte MP4s from cache.

5. **MACROBLOCK ALIGNMENT & MONOTONIC TIMESTAMPS:**
   - Always align video `width` and `height` to multiples of `16` (`dimension and 15.inv()`).
   - Always derive video and audio presentation timestamps (`presentationTimeUs`) from a shared monotonic clock (`System.nanoTime() / 1000L`) minus cumulative pause duration (`pausedDurationUs`). Never mix `System.currentTimeMillis()` with `SystemClock.elapsedRealtimeNanos()`.
