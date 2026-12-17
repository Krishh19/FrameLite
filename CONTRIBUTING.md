# Contributing to FrameLite

Thank you for helping improve **FrameLite** (`com.framelite.recorder`)! FrameLite is engineered to record 60/90/120 FPS screen video with dual audio while keeping total process PSS memory strictly under **50 MB RAM**. Every contribution must preserve the project's architectural guardrails defined in [`CLAUDE.md`](CLAUDE.md) and [`PRD.md`](PRD.md).

---

## Architectural Guardrails (Required for All PRs)

1. **Zero-Copy Hardware Video Only**
   - **Never** use `ImageReader`, `Bitmap`, `PixelCopy`, `Canvas` frame reads, or OpenGL `glReadPixels` in the capture path.
   - **Always** stream `VirtualDisplay` directly into `MediaCodec.createInputSurface()` (`COLOR_FormatSurface`).
   - **Never** replace `MediaCodec` + `MediaMuxer` with `MediaRecorder` — FrameLite depends on pause-compensated monotonic PTS, `KEY_REPEAT_PREVIOUS_FRAME_AFTER`, and synchronized Q8 audio mixing.
   - Align capture dimensions to multiples of `16` (`dimension and 15.inv()`, minimum `16`).

2. **Zero Hot-Loop Heap Allocations**
   - **Never** allocate `ByteArray`, `ShortArray`, `FloatArray`, `List`, `ByteBuffer`, or wrapper objects (such as `ByteBuffer.asShortBuffer()`) inside `VideoEncoderEngine.drainLoop()`, `ZeroAllocAudioMixer.audioLoop()` / `captureAndMixChunk()` / `feedEncoder()`, or `MuxerSyncController` once started.
   - Reuse pre-allocated primitive `ShortArray` buffers (`primaryBuf`, `secondaryBuf`, `mixBuf`) and perform Q8 fixed-point `Int32` arithmetic (`(sample * gainQ8) shr 8`) clamped to `[-32768, 32767]`.
   - Keep the microphone `AudioRecord` blocking read as the 48 kHz master clock in `INTERNAL_AND_MIC` mode, and read `AudioPlaybackCapture` with `AudioRecord.READ_NON_BLOCKING` (with silent pacing in `INTERNAL_ONLY`) so silent screens never deadlock the audio thread.
   - Derive all presentation timestamps (`presentationTimeUs`) from a shared pause-compensated monotonic clock (`MonotonicPtsClock` / `System.nanoTime() / 1_000L` minus paused duration). Never mix `System.currentTimeMillis()` with `SystemClock.elapsedRealtimeNanos()`.

3. **Native `View` Discipline in Overlays & Lean UI**
   - **Never** introduce Jetpack Compose, WebView, or Lottie into `FloatingControlOverlay` (`WindowManager` overlay) — use lightweight programmatic native Android `View` widgets only.
   - Keep `MainActivity` lean with XML + ViewBinding, avoid decoding `Bitmap` thumbnails in `MediaStoreRecordingsLoader`, and ensure `MainActivity` calls `finish()` immediately upon capture start so UI memory is reclaimed.

4. **AGP 9.0+ Built-in Kotlin & API 29–36 Compatibility**
   - **Do not** add `id("org.jetbrains.kotlin.android")` to `build.gradle.kts` — AGP `9.0.1` provides built-in Kotlin automatically.
   - Maintain `minSdk = 29`, `compileSdk = 36`, and `targetSdk = 36`.
   - Guard all API 30+ / 33+ / 34+ platform APIs (for example `Build.VERSION_CODES.R` for `currentWindowMetrics` and `MediaFormat.KEY_LATENCY`, `Build.VERSION_CODES.TIRAMISU` for `POST_NOTIFICATIONS` and typed extras, and `Build.VERSION_CODES.UPSIDE_DOWN_CAKE` for `TileService.startActivityAndCollapse(PendingIntent)`).
   - Keep `MediaProjection` consent strictly single-use per session, register `MediaProjection.Callback` **before** calling `createVirtualDisplay()`, match `ServiceCompat.startForeground()` type flags to actually granted permissions, and stream recordings directly to `MediaStore` `ParcelFileDescriptor` (`IS_PENDING = 1` → `0`).

5. **Never Commit Secrets or Build Artifacts**
   - Do **not** commit `keystore/`, `keystore.properties`, `local.properties`, `*.jks`, `*.p12`, `*.keystore`, or `*.apk`/`*.aab` files. Use [`keystore.properties.example`](keystore.properties.example) as a local template only.

---

## Development Workflow & Pre-PR Checks

1. Fork the repository and create a topic branch from `main`.
2. Make focused changes following existing Kotlin style and package organization under `app/src/main/java/com/framelite/recorder/`.
3. Add or update JVM unit tests under `app/src/test/java/com/framelite/recorder/` for pure logic changes (models, Q8 mixing math, PTS normalization, trimmer range validation, preferences).
4. Run all verification checks locally before opening a pull request:

```bash
# Linux / macOS (use .\gradlew.bat on Windows)
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
```

5. Confirm `testDebugUnitTest` passes with zero failures/skips, `lintDebug` passes with zero errors, and `git status` contains no untracked secrets or binary artifacts.
6. Open a pull request using the repository's [Pull Request Template](.github/PULL_REQUEST_TEMPLATE.md).
