# On-device OmniParser V2 (option A)

## Intent
Agents need element positions on screens the accessibility tree misses (games, canvas, maps).
Detection runs inside the Android app.

## Approaches
- **A (chosen):** OmniParser V2 `icon_detect` as ONNX + ML Kit OCR. Boxes, text, tap centers. No icon descriptions.
- B: A plus Florence-2 captions downloaded at first run. Full parser; hundreds of MB, slow, heavy RAM.
- C: App calls a PC server. Full quality; needs the PC nearby.

## Goals
- `GET /parse` returns elements in device pixels, usable with `/tap`.
- `companion parse [--find X] [--click]`.
- Merge behaviour matches OmniParser: conf 0.05, NMS IoU 0.1, overlap 0.7, inside ratio > 0.80.

## Non-goals
Icon captions, annotated images, non-Latin OCR, binary-socket protocol changes.

## Constraints
- minSdk 26. Model is not committed: exported from `microsoft/OmniParser-v2.0`
  revision `f55d0750e5b94db2125ef0b45b0fa4a85ddc59b4` at build time.
- `companion.py` stays standard-library only.
- Detector weights are AGPL-3.0; distributing the APK carries that license. Owner to decide on a LICENSE file.
- `/parse` must not resize the shared VirtualDisplay.
