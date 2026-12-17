# ADAS — Session Handover

Pick up the **ADAS** project: an on-device AI dashcam for Indian roads. The product is
the Android app in `android_app/` (Kotlin + Compose + TFLite); the phone is the edge node
(no cloud dependency). New: `cloud/` holds the Phase-4 model-agnostic server scaffolds.
Repo root (WSL): `/mnt/c/Users/MANISH KUMAR/Desktop/Engineering Projects and Learning/ADAS`.

## Current state (2026-12-14)

**Phase 3 + Jev flywheel — verified on Galaxy A55 (`SM-A556E`), live PC server, and CI/unit suites:**

| Item | Status |
| --- | --- |
| YOLOv8n/IDD 12-class model + OTA dynamic loader (`InferenceEngine.kt`, `ModelLoader.kt`) | ✅ **Verified on Galaxy A55 (2026-12-14):** 2×2 CPU vs GPU benchmark complete (INT8 CPU XNNPACK **19.98 ms** vs GPU **53.58 ms**; FP32/FP16 CPU **62.17 ms** vs GPU **53.56 ms** → default stays **CPU XNNPACK + INT8**). Dynamic `filesDir/models/` (`active.tflite`, SHA-256 `active.json`, `labels.txt`, `thresholds.json`) + `NormalizedRoi` + two-threshold `detectWithLowConfidence()` all live-verified. |
| OBD-II ELM327 **BLE** telemetry (`obd/` package) | 🟡 Multi-PID: speed `010D` + RPM `010C` + coolant `0105` + throttle `0111` (generic `parseMode01`, round-robin poller, sim emits all four, Settings "Engine" row, fields ride in `AnomalyPacket` → JSONL lake). Unit-tested; **real ELM327 BLE dongle hardware test pending**. |
| GNSS geotagging (`geo/`) | ✅ Verified live (HUD readout + tags packets; also HUD speed fallback via GPS speed-over-ground). |
| Event recorder + selective upload (`rec/`, `upload/`) | ✅ **Verified live phone → PC (`adb reverse :8137`, 2026-12-14):** `EventRecorder` captures redacted JPEG clips (`filesDir/events/`), `UploadClient.uploadClip()` POSTs redacted clips to `/ingest/clip` (Wi-Fi-gated, `X-API-Key`), and `UploadClient.syncModel()` fetches `/models/latest` (`v1.1.0-idd-int8`, SHA-256 verified). MP4 muxing behind `writeClip` remains an optional upgrade. |
| PII blur (`privacy/`, `FrameAnalyzer.kt`) | 🟡 Face + `person`/`rider` bounding-box redaction burnt into stored JPEG clips on a dedicated drop-oldest `LatestFrameDispatcher` background worker (never stores unredacted frames on `FaceBlurrer` error). **Plate blur + MediaPipe face upgrade remain open.** |

**The model:** 12 classes in order — person, rider, car, truck, bus, motorcycle, bicycle,
autorickshaw, animal, traffic_sign, traffic_light, vehicle_fallback
(`android_app/.../assets/idd_labels.txt`). Deployed at
`android_app/app/src/main/assets/yolov8n.tflite` (3.2 MB INT8). Trained weights:
`~/adas-data/runs/detect/idd_yolov8n/weights/best.pt` (WSL). mAP50 0.284 overall;
autorickshaw 0.49, rider 0.36; weak: traffic_light 0.05, animal 0.08, vehicle_fallback 0.03.
Confidence threshold 0.30 (INT8 compresses scores).

**Phase 4 (model-agnostic infra only — see firewall). ✅ VERIFIED 2026-12-14: `cloud/tests/` now holds **102/102 passing tests** (`python3 -m unittest discover -s cloud/tests -v`) plus **6/6** training/export tests (`training/test_train_export.py`), and the live phone → ingestion → TypeSafe AI Jev (`jev-1.14.0`) triage → scene-graph pipeline ran end-to-end on Galaxy A55 captures.**

- `cloud/ingestion/server.py` — **multi-tenant** ingestion service (stdlib): API-key→tenant
  auth (`ADAS_API_KEYS="key:tenant,admin:*"`), tenant-isolated `/anomalies` + `/stats` +
  dashboard with device/label filters, SQLite auto-migration. Verified: phone→cloud live +
  10/10 auth/tenancy tests. Data in `cloud/ingestion/data/` (gitignored).
- `training/train_v2.py` — v2 commercial-track training entry, **firewall enforced in code**
  (refuses IDD-derived weights/data, requires provenance ack, writes `provenance.json`,
  `--check-only` mode). All 3 gates verified.
- `cloud/scene_graph/annotate.py` — packets → scene graphs (ego + road users + co-occurrence
  edges + risk tag mirroring the app's alert logic). Verified on the live lake (8/8).
- `cloud/vlm/finetune_vlm.py` — LoRA + projection-MLP harness, frozen backbones, trains
  adapters only; `--smoke` verifies loss decreases on real lake packets (needs `~/adas-train`
  venv). GOTCHA fixed: never LoRA-inject into `nn.MultiheadAttention` (it reads
  `out_proj.weight` directly, bypassing forward()).

**Architecture pattern (reuse it):** `TelemetrySource` interface (obd/) with real + simulated
impls behind ViewModel-owned StateFlows; all capability packages (`obd/`, `geo/`, `upload/`,
`privacy/`) are **decoupled from `InferenceEngine`** = model-agnostic = firewall-safe.

## Git / commit state — READ THIS

- Active branch: **`feat/jev-flywheel-model-upgrades`** (branched from `main` at `9d5d71d`, with commits `639e5d9` and `1dadea5`, plus local handover/batch updates as of `2026-12-14`).
- **An auto-commit-AND-PUSH tool has run on this machine historically** (committed+pushed `d6ada55` and `6a37ec5` without being asked). Assume anything in the working tree on `main` may get swept to GitHub — stay on feature branches when staging WIP.
- Git identity set repo-locally to `BHUKKADDD` (matches history). `gh` CLI not installed.

## CRITICAL gotchas

- **NCHW vs NHWC & normalized output:** Bundled `yolov8n.tflite` takes `[1,3,320,320]` NCHW planar (`preprocessBitmap` now dynamically reads input/output tensor shapes and handles NCHW or NHWC in a single pass; interleaved on an NCHW model scrambles channels to zero detections). Output `[1,16,2100]` is **already normalized [0,1]** — never divide by input size. `FrameAnalyzer` rotates frames upright; letterbox in / un-letterbox out (and un-crop `NormalizedRoi` when set); preview `FIT_CENTER`; overlay maps via `frameAspect`.
- **Build only in WSL** (`JAVA_HOME=$HOME/jdk17`, `ANDROID_HOME=$HOME/Android/Sdk`,
  `cd android_app && ./gradlew assembleDebug`). Windows Gradle is broken (AF_UNIX).
- **adb runs on Windows**, callable from WSL:
  `"/mnt/c/Users/MANISH KUMAR/AppData/Local/Android/Sdk/platform-tools/adb.exe"`.
  Wireless A55 (SM-A556E): if `adb devices` is empty, `adb.exe kill-server` then
  `adb.exe mdns services` — auto-reconnects in seconds (pairing persists). Phone screen sleep
  drops the connection; `input keyevent KEYCODE_WAKEUP` + swipe-up unlocks.
- **Stale adb reverse:** device port **8000 is permanently stuck** from a dead adb server
  (survives transport drops; only a device reboot clears it). For device upload tests:
  `adb reverse tcp:8137 tcp:8000` and temporarily point `AdasViewModel.uploadEndpoint` at
  `:8137` (source is back at `:8000`; the currently-installed APK still uses `:8137`).
- **Long WSL jobs:** Bash tool `run_in_background`, not `nohup &`.

## License firewall (decided, non-negotiable)

v1 model = IDD = **non-commercial research only**. Phase 4/5 = commercial = **v2 model required**.
Go-to-market: **license the pipeline, not the model** (partner brings data, owns their v2).
Hard rules: (1) v2 trains from **stock `yolov8n.pt`**, never IDD `best.pt`; (2) Ultralytics is
**AGPL-3.0** → Enterprise License or permissive-detector swap for commercial v2.
Model-agnostic infra (OBD/GNSS/upload/PII/ingestion/dashboard/VLM-harness) is fine to build
now — it never touches the model — but must not ship commercially bundled with the v1 IDD model.

## Environment

- VS Code **Remote-WSL** (Ubuntu). Training venv `~/adas-train` (torch ROCm 7.2.4, RX 7700 XT;
  `source training/env.sh` sets HSA overrides). Dataset `~/adas-data/` (outside repo, gitignored).
- Ingestion service: `python3 cloud/ingestion/server.py` → dashboard at `http://localhost:8000`.

## Roadmap — ALL EIGHT ITEMS IMPLEMENTED 2026-08-05

Ranked after a research pass on the India ADAS regulatory landscape and the 2026
detector/runtime ecosystem, then worked through in order. **Every item below is built,
wired and unit-tested: 149 Android unit tests + 80 cloud tests, all green.** What is *not*
done is on-road validation of the new features — none of this has run on the A55 yet.

Test commands:
```
cd android_app && ./gradlew testDebugUnitTest      # 149 tests
python3 -m unittest discover -s cloud/tests -v     # 80 tests
```

Per-item status follows; the rationale for each choice is preserved.

1. ✅ **`cloud/` test suite** — `cloud/tests/`, 80 tests (32 ingestion / 25 scene-graph /
   23 VLM). VLM tests skip cleanly without torch. **Found and fixed a real bug:**
   `?limit=<non-numeric>` raised inside `fetch()`, killing the handler thread and dropping
   the connection with no response, reachable by any authenticated caller.
2. ✅ **DDAWS — driver drowsiness & attention (`dms/`)**, 36 tests. MoRTH GSR 184(E) makes
   this **legally mandatory** in India for M2/M3/N2/N3: new models 2026-04-01, existing
   models **2026-10-01**. EAR + time-weighted PERCLOS + MAR yawn detection + head-yaw
   attention proxy, with a 5 s per-driver calibration (a narrow-eyed driver at their own
   baseline is explicitly tested not to alert). Wired into the ViewModel and a Settings
   section with a scripted-drowsy-driver simulator. **Touches no detector → firewall-clean.**
   ⚠️ **Remaining:** the real MediaPipe source. Needs `tasks-vision` + `face_landmarker.task`
   (~3 MB) — step-by-step note at the foot of `dms/FaceLandmarkSource.kt`. The analyzer
   behind the interface is production code; only the landmark feed is simulated.
3. ✅ **TTC-based FCW (`fcw/`)**, 32 tests. Replaced the center-zone presence test.
   Greedy-IoU tracking + Kalman filter + ego-corridor geometry + track maturity gating.
   **Design note worth keeping:** the filter tracks **inverse** box width, not width.
   `w = K/d`, so width *accelerates* on approach and a constant-velocity filter on it lags
   exactly when it matters — overstating TTC, i.e. warning late. `u = 1/w ∝ d` is linear for
   a constant-speed approach, making the filter exact. There is a regression test
   (`ttc estimate is not biased late`) guarding this.
4. ✅ **REC event recorder (`rec/`)**, 18 tests. Pre-roll ring buffer + post-roll, clip
   extension on re-trigger with a hard cap, cooldown, flush-on-teardown. Triggered
   automatically on DANGER and manually by the REC button.
   **Deviation from the original plan, deliberately:** buffers redacted frames from the
   existing ImageAnalysis stream rather than adding a CameraX `VideoCapture`. Reasons in
   order: (a) frames are redacted *before* storage so PII never lands on disk in the clear —
   a parallel VideoCapture writes the raw sensor stream, which the privacy roadmap forbids;
   (b) `Recorder` has no ring buffer anyway; (c) a second video use case contends with the
   front camera DDAWS wants. Trade: clips are ~15 FPS JPEG sequences, not H.264. MP4 muxing
   is a self-contained upgrade behind `EventRecorder.writeClip`.
5. ✅ **LDW (AIS-188) (`lane/`)**, 21 tests. Scanline gradient search + least-squares fit +
   hysteresis + 60 km/h speed gate (UNECE R130, which AIS-188 follows). Classical CV, no
   model, no licence. Unmarked roads report `NO_LANE` rather than guessing.
   **Fixed a real bug found by a test:** collinear-in-y points slipped past an absolute
   epsilon in float arithmetic and produced a wild slope; now guarded on y-variance.
   ⚠️ **Known false-positive source:** no turn-indicator signal is available over OBD-II, so
   a signalled lane change is indistinguishable from a drift.
6. ✅ **v2 permissive-detector track** — `training/train_v2.py` now takes
   `--arch {yolov8,rfdetr}`. **RULE 3 was an unenforced printed reminder and is now a gate:**
   `--arch yolov8` refuses to run without `--accept-agpl`. RF-DETR (Apache-2.0) clears
   *both* firewall halves at once, and provenance.json records `commercially_clean`. All
   four gate paths verified by hand. Full retrain still gated on partner data.
   ⚠️ RF-DETR output is DETR-style `[boxes, logits]`, **not** YOLOv8's `[1,16,2100]` —
   `InferenceEngine.parseOutput()` needs a rewrite for it (no NMS, cxcywh in [0,1], sigmoid
   on logits).
7. ✅ **GPU delegate** implemented in `InferenceEngine` with `CompatibilityList` probing and
   safe fallback (catches `Throwable` — OEM builds throw `LinkageError`), plus explicit
   delegate cleanup in `close()`. **NNAPI deliberately not used: deprecated in Android 15.**
   ⚠️ **Left OPT-IN, default stays XNNPACK CPU.** The model is INT8, and INT8-on-GPU is not
   automatically faster than INT8-on-XNNPACK — it needs measuring on the A55. Switching the
   safety path on an unmeasured assumption is the wrong trade. Flip via the `accelerator`
   constructor arg and compare against the 12–15 FPS baseline.
   (Also corrected the Settings sheet, which advertised the deprecated "NNAPI / GPU Auto".)
8. ✅ **Event narration (`narrate/`)**, 20 tests. Event-context assembly + VLM prompt
   rendering + a deterministic `TemplateNarrator` that ships today.
   ⚠️ **The Gemma 3n binding is NOT built.** It needs the LiteRT-LM Kotlin API (*not*
   MediaPipe's LLM Inference API — maintenance-only) and a ~1.5 GB `.litertlm` INT4 asset,
   too large to bundle, so it must be downloaded on first use. Note the template narrator is
   not merely a placeholder: it never hallucinates a road user that was not detected. The
   VLM's real value is describing what labels cannot — surface, weather, whether a
   pedestrian was already crossing — and that needs the frames.

**Deliberately NOT doing:** BSIS/MOIS (AIS-186/187) need side/front-mount cameras — not
phone-feasible.

## Completed workstream (2026-12-14): Server-side Jev flywheel + phone-side upgrades

Implemented across three parallel Herdr streams (`t64` Orchestrator, `t65` Hydrogen, `t63` Codex) on branch `feat/jev-flywheel-model-upgrades`, integrated, and verified (**200/200 Android JVM tests + 102/102 cloud Python tests + 6/6 training/export Python tests + live `PipelineDeviceTest` & `adb reverse` end-to-end on Galaxy A55**):

### 1. Server-side loop (`cloud/`)
- ✅ **Redacted keyframe/clip ingestion (`cloud/ingestion/server.py`):** `POST /ingest/clip` (refuses unredacted clips, sanitizes `clipId`/filenames, persists redacted JPEGs + SQLite `clips` table + `clips.jsonl`, optional `TRIAGE_HOOK`) and tenant-scoped `GET /clips`.
- ✅ **TypeSafe AI Jev triage module (`cloud/triage/jev_triage.py`):** stdlib client for `POST /v1/systemone` (`TYPESAFE_API_KEY`, `TypeSafe-Danger-Zone-Images: true`) using `score`/`choice`/`noul` to verify FCW alerts (`0.3–0.7` → `human_review`), mine weak classes (`traffic_light`, `animal`, `vehicle_fallback`) and hard conditions (`night`, `rain`, `unmarked_road`), and enforce the ToS firewall in code (`FirewallViolationError` on `box`/`bbox`/`detect`).
- ✅ **Live Jev + OTA + scene-graph verification (`2026-12-14`):**
  - Live phone-to-PC `adb reverse` (`tcp:8137` → `tcp:8137`) **OTA sync** (`v1.1.0-idd-int8`, SHA-256 verified) and **redacted clip upload** verified end-to-end from Galaxy A55 (`PipelineDeviceTest`, `1.39 s` with live server-side Jev triage).
  - Live **TypeSafe AI Jev (`jev-1.14.0`)** batch triage verified across **13 real Galaxy A55 road clips** (`39.7 s` for 12 newly uploaded clips; `score`/`choice`/`noul`): **7 `hard_negative_fp`** → `curated_for_teacher`, **6 `uncertain`** (`0.39–0.57`) → `human_review`, **3 mined weak-class `traffic_light`** (including `0.89` on `frame_0000.jpg` missed on-device), and **2 mined `hard_condition:unmarked_road`**.
  - **Triage-enriched scene graph (`cloud/scene_graph/annotate.py`):** verified end-to-end across all 13 live-triaged clips (`scene_graphs_enriched.jsonl`, `scene_attributes`, refined `risk`, firewall provenance) while keeping `sg-v0` backward-compatible.
- ✅ **Model manifest & file serving (`cloud/ingestion/server.py`):** `GET /models/latest` (version, format, `downloadUrl`, auto/explicit SHA-256, `labels`, `thresholds`) and path-traversal-guarded `GET /models/files/<relpath>`.
- ✅ **Tests (`cloud/tests/` + `training/`):** **102/102** cloud Python tests (40 ingestion/clips/models, 11 mocked Jev triage, 28 scene-graph, 23 VLM) and **6/6** training/export Python tests passing.

### 2. Phone-side & training/export upgrades
- ✅ **Inference, threading & dynamic model loading (`FrameAnalyzer.kt`, `InferenceEngine.kt`, `ModelLoader.kt`):**
  - `FrameAnalyzer.kt`: decoupled `FaceBlurrer` + `EventRecorder.offerFrame()` onto a dedicated single-thread `LatestFrameDispatcher` (drop-oldest backpressure, safe bitmap ownership/recycling, `close()` wired in `AdasCameraScreen.kt`).
  - `InferenceEngine.kt` + `ModelLoader.kt`: single-pass `FloatArray` + bulk `FloatBuffer.put()` preprocessing, dynamic NCHW/NHWC & rectangular/square tensor shapes, optional road-horizon `NormalizedRoi`, per-class `thresholds.json`, `detectWithLowConfidence()` (`DetectionBatch`), SHA-256-verified `filesDir/models/active.tflite` loading with bundled fallback, and GPU delegate opt-in + inference latency metrics.
- ✅ **Tracking, redacted clip upload, OTA sync & export/train (`fcw/`, `upload/`, `export_model.py`, `training/train_v2.py`):**
  - `fcw/CollisionEstimator.kt` + `CollisionSignals.kt`: ByteTrack-style two-threshold `updateScored()` (low-confidence `0.15–0.40` recovers active tracks only) + lane-aware `isInEgoPath(box, leftLane, rightLane)` wired into `AdasViewModel`.
  - `upload/UploadClient.kt`: Wi-Fi-gated `uploadClip()` (`POST /ingest/clip`), `syncModel()` (`GET /models/latest` + SHA-256 verification + atomic staging/rollback), and `X-API-Key` support, wired into `EventLogScreen.kt` and `SettingsSheet.kt`.
  - `export_model.py` + `training/train_v2.py`: `--fp16`, rectangular `--imgsz`, `--emit-manifest`, augmentation hooks (`--copy-paste`, `--mosaic`, `--mixup`, `--class-balance`), and Apache-2.0 `RF-DETR-Large` → `RF-DETR-Nano` teacher metadata with all three license firewall gates intact.
- ✅ **Galaxy A55 (`SM-A556E`, Exynos 1480 / AMD Xclipse 530) 2×2 hardware benchmark (2026-12-14):**
  - Bundled INT8 `yolov8n.tflite` (3.3 MB): CPU XNNPACK (4 threads) **19.98 ms/frame** (~50 FPS ceiling) vs. Xclipse 530 GPU **53.58 ms/frame** (~18.7 FPS).
  - Dynamic FP32/FP16 `idd-yolov8n-fp32` (12.2 MB, SHA-256 verified): CPU XNNPACK (4 threads) **62.17 ms/frame** (~16.1 FPS) vs. Xclipse 530 GPU (FP16 `precisionLossAllowed=true`) **53.56 ms/frame** (~18.7 FPS).
  - Default kept at **CPU XNNPACK + bundled INT8** (~2.7× faster than GPU on A55), with GPU delegate toggle exposed in Settings and `files/models/thresholds.json` provisioned for weak classes (`traffic_light: 0.25`, `animal: 0.28`, `vehicle_fallback: 0.30`).

## THE NEXT THING TO DO (remaining open work as of 2026-12-14)

Bench, unit, device-benchmark, and live `adb reverse` OTA/triage/scene-graph integration are all verified. What remains:

1. **On-road validation of the new async / ByteTrack / lane-corridor stack:** Drive the Galaxy A55 with the `feat/jev-flywheel-model-upgrades` build (rigid centered windshield mount, `CPU XNNPACK + INT8` default) to validate `FrameAnalyzer` `LatestFrameDispatcher` FPS headroom, `CollisionEstimator.updateScored()` low-confidence track recovery, lane-corridor `isInEgoPath` gating, and `thresholds.json` weak-class sensitivity on real Indian traffic.
2. **Real MediaPipe DMS landmark source + plate blur + MP4 muxing:**
   - Replace the simulated feed in `dms/FaceLandmarkSource.kt` with `tasks-vision` + `face_landmarker.task` (~3 MB) for live front-camera DDAWS.
   - Add license-plate detection/blur alongside `FaceBlurrer` in `privacy/`.
   - Upgrade `EventRecorder.writeClip` (`rec/`) from JPEG frame sequences to MP4 muxing.
3. **LiteRT-LM Gemma 3n narration (`narrate/`):** Wire the LiteRT-LM Kotlin binding and on-demand ~1.5 GB `.litertlm` INT4 download behind the existing `EventNarrator` prompt/context pipeline.
4. **Commercial v2 non-IDD dataset:** Train a commercially clean YOLOv9-t on partner/non-IDD data (`training/train_v2.py --arch libreyolo`, preserving all 3 license firewall gates) and convert it with `training/export_libreyolo.py`. The file has the output the app already reads, so no new parser is needed. RF-DETR Nano was dropped because it took about 610 ms per image on the Galaxy A55.
5. **Real ELM327 BLE dongle hardware test (`obd/`):** Verify live multi-PID polling (`010D`, `010C`, `0105`, `0111`) against a physical OBD-II adapter in a vehicle.
