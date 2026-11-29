# M-fps — less work per frame (toward 60 fps) and faster first appearance

**Lead: Opus 5.5 · 2026-11-29 · branch `ccr-71736320-swed57` · owner instruction: do it, no android-reviewer, no consultant.**

## Analysis
- Pipeline is serial on the capture thread (`FramePipeline.process`): full-frame RGBA copy → detector
  (pre + inference + post) → tracker → snapshot. There is no fps cap; fps = 1000 / per-frame cost (§1 target 60 fps).
- Capture is `captureScale` 0.5 of the display: on the Poco X7 Pro (1220x2712) that is 610x1356 = 827k px, while
  the built-in model input is 448x960 (portrait) / 960x448 (landscape). The copy and the pre-processing resize work
  on ~2x more pixels than the model can use; the VirtualDisplay can scale for free in the compositor.
- A new person is shown only after `trackConfirmHits` = 3 hits, also when the detection is certain.

## Tasks (sequential, implementer, tests first)
| # | Goal | Files | Tests first | Acceptance | Size |
|---|---|---|---|---|---|
| T1 | Capture no larger than the model needs: effective scale = min(`captureScale`, smallest scale at which the capture covers the active model input on both sides), clamped to `MIN_CAPTURE_SCALE..captureScale`; re-plan when the active model (orientation / import) changes; a model of unknown size keeps `captureScale` (fail closed) | `capture/CapturePlanner.kt`, `capture/CaptureSession.kt`, `TrackerConfig` (only if a constant is needed) | planner: 1220x2712 display + 448x960 model gives a capture ≥ 448x960 and < 610x1356; landscape analogue; model larger than half capture keeps `captureScale`; never below model size; invalid sizes → null | @Test count up; no geometry file touched; HUD/diagnostics show the new capture size | S/M |
| T2 | Instant confirm: a new track whose birth detection score ≥ `trackInstantConfirmScore` (new `TrackerConfig` field with bounds + validation, default 0.6) is confirmed at once; lower scores keep `trackConfirmHits` | `core/tracking/Tracker.kt`, `TrackerConfig.kt` | tracker: high-score detection is CONFIRMED on frame 1; low-score one is TENTATIVE until 3 hits; config bounds rejected | existing tracker scenarios and Metrics thresholds unchanged | S |

Then push and PR (owner merges). Not in scope: pipelining copy/inference (thread table change), NPU.

## Outcome (2026-11-29)
- T1 done (8778dfc): verify PASS, +9 @Test (2316).
- T2 dropped by the lead: with the 0.6 default, 33 existing tests fail, among them S9 "short false positives show
  nothing" — a high-score false positive of 1–2 frames would be drawn. The gain is only (trackConfirmHits − 1) frame
  intervals (~33 ms at 60 fps), so it does not pay for losing false-positive protection. Patch kept outside the repo.
