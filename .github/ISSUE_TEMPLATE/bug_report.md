---
name: Bug Report
about: Report a crash, recording glitch, A/V sync drift, or permission issue in FrameLite
title: "[Bug]: "
labels: ["bug"]
assignees: []
---

## Bug Description
A clear and concise description of what happened.

## Steps to Reproduce
1. Open FrameLite with configuration: ...
2. Start recording via (MainActivity / Quick Settings Tile)...
3. Trigger action (e.g., pause, toggle mic mute, lock screen, trim)...
4. Observe issue...

## Expected Behavior
What you expected to happen.

## Actual Behavior
What actually happened (including whether the MP4 finalized or became unplayable).

## Device & Recording Configuration
- **Device Model & SoC:** e.g., Pixel 8 / Galaxy S24
- **Android Version / API Level:** e.g., Android 15 (API 35)
- **FrameLite Version:** e.g., v1.0.0
- **Quality Preset & FPS:** e.g., 1080p 60 FPS / 1080p 120 FPS
- **Bitrate:** e.g., Auto / 16 Mbps
- **Video Codec:** H.264 AVC / H.265 HEVC
- **Orientation Lock:** Auto / Portrait / Landscape
- **Audio Mode & Gains:** e.g., Internal + Mic (Mic 100%, System 100%)
- **Floating Control Bubble:** Enabled / Disabled

## Logs / Stack Trace
If reproducible via `adb logcat`, paste relevant logs (e.g., `ScreenRecordService`, `VideoEncoderEngine`, `ZeroAllocAudioMixer`, `MuxerSyncController`, `LosslessVideoTrimmer`):

```text
Paste logcat output here
```

## Checklist
- [ ] Tested on the latest release (`v1.0.0`) or `main` branch.
- [ ] Verified this is not caused by an upstream Android OEM restriction (e.g., app opting out of `AudioPlaybackCapture`).
