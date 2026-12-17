---
name: Feature Request
about: Suggest an enhancement that fits FrameLite's low-memory (< 50 MB RAM) architecture
title: "[Feature]: "
labels: ["enhancement"]
assignees: []
---

## Problem / Use Case
Describe the screen-recording or editing workflow problem you want to solve.

## Proposed Solution
Describe the behavior or UI/engine change you would like to see.

## Architectural Alignment
FrameLite targets **< 50 MB RAM** via zero-copy hardware encoding, zero-allocation PCM audio mixing, and native `View` overlays. Briefly explain how this feature can stay within those constraints (or avoid allocating memory on hot capture paths):

- **Impact on capture/drain loops:**
- **Impact on overlay / Activity memory:**
- **Android API level considerations (API 29–36):**

## Alternatives Considered
Any alternative approaches or workarounds you considered.
