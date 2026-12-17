## Summary
Briefly describe what this PR changes and why.

## Related Issue
Closes #

## Verification & Testing
Please check every command you ran locally after your final edit:
- [ ] `./gradlew testDebugUnitTest` (all JVM unit tests pass)
- [ ] `./gradlew lintDebug` (0 errors)
- [ ] `./gradlew assembleDebug` (build succeeds)
- [ ] Tested on physical device / emulator (Device & Android API level: __________)

## Architectural Checklist (`CLAUDE.md` & `PRD.md`)
- [ ] **Zero-copy video:** No `ImageReader`, `Bitmap`, `PixelCopy`, `Canvas` frame reads, `glReadPixels`, or `MediaRecorder` used.
- [ ] **Zero hot-loop allocations:** No `ByteArray`/`ShortArray`/`FloatArray`/`List`/`asShortBuffer()` allocations inside `VideoEncoderEngine`, `ZeroAllocAudioMixer`, or post-start `MuxerSyncController` loops.
- [ ] **Native `View` overlay:** No Jetpack Compose, WebView, or Lottie added to `FloatingControlOverlay`; `MainActivity` remains lean and calls `finish()` on capture start.
- [ ] **AGP 9.0+ & API 29–36 compliance:** No `org.jetbrains.kotlin.android` plugin added; `minSdk = 29`, `compileSdk = 36`, `targetSdk = 36` preserved; API 30+/33+/34+ calls guarded; single-use `MediaProjection` + `registerCallback` before `createVirtualDisplay()`.
- [ ] **Repo hygiene:** No keystores, `keystore.properties`, `local.properties`, or binary APKs/AABs staged.
