# OmniParser V2 On-Device Implementation Plan

**Goal:** `GET /parse` inside the app. **Spec:** `../specs/2026-12-11-omniparser-v2-design.md`
**Stack:** ONNX Runtime Android, ML Kit bundled Latin OCR, Ultralytics (export only).

## Constraints
See spec. Values: imgsz 1280, conf 0.05, NMS 0.1, overlap 0.7, inside 0.80, pad 114.

## Review focus
Zero detections; zero OCR lines; landscape screens; zero-area boxes; concurrent `/parse`; capture not granted.

## Tasks
- [x] 1. `tools/export_icon_detect.py` -> `app/src/main/assets/icon_detect.onnx` (dynamic H/W, gitignored). Verify output `[1,5,N]`.
- [x] 2. `parse/ParseCore.kt` (pure Kotlin): `letterbox(w,h)`, `decode(raw, conf, lb)`, `nms(boxes, iou)`, `merge(icons, texts, iou)`.
      JVM tests first in `app/src/test/.../ParseCoreTest.kt`; golden fixture from OmniParser's Python merge.
- [x] 3. `parse/ScreenParser.kt` (ORT + ML Kit), `/parse` route, Gradle deps, ProGuard keep. Check `assembleDebug`.
- [x] 4. `companion.py` `parse` subcommand, SKILL.md, API reference, README, installers' notes.
- [x] 5. `build.yml`: export step and unit tests.
