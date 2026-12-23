<div align="center">

# ADAS — AI Dashcam for Indian Roads

**A full-stack, on-device Advanced Driver Assistance System built for India's chaotic, unstructured traffic — powered by a native Android app running real-time object detection entirely on your smartphone's camera, with zero cloud dependency.**

[![Android](https://img.shields.io/badge/Platform-Android%207.0%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white)](#android-adas-app)
[![Kotlin](https://img.shields.io/badge/Language-Kotlin-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](#tech-stack)
[![TFLite](https://img.shields.io/badge/Inference-TensorFlow%20Lite-FF6F00?style=for-the-badge&logo=tensorflow&logoColor=white)](#inference-engine)
[![CameraX](https://img.shields.io/badge/Camera-CameraX%201.4-4285F4?style=for-the-badge&logo=google&logoColor=white)](#camerax-pipeline)

Led by [Sushant Mishra](https://github.com/sushant-mishra-dtu) · [Contributors](#contributors)

</div>

---

## Table of Contents

- [The Problem — Why India Needs Its Own ADAS](#the-problem--why-india-needs-its-own-adas)
- [The Solution — Phone as the Edge Node](#the-solution--phone-as-the-edge-node)
- [System Architecture](#system-architecture)
- [Android ADAS App](#android-adas-app)
  - [CameraX Pipeline](#camerax-pipeline)
  - [Inference Engine](#inference-engine)
  - [Detection Overlay](#detection-overlay)
  - [Car Data Features](#car-data-features-obd2-experimental)
- [ESP32-P4 Firmware](#esp32-p4-eye-firmware-archived)
- [Build from Source](#build-from-source)
- [Install](#install)
- [Changing the Model](#changing-the-model)
- [Tech Stack](#tech-stack)
- [Roadmap](#roadmap)
- [Contributors](#contributors)
- [License](#license)

---

## The Problem — Why India Needs Its Own ADAS

Standard ADAS systems are trained on orderly Western roads — clear lane markings, rule-following drivers, predictable intersections. They **consistently fail in India**.

| Problem | Root Cause |
|---------|-----------|
| False emergency braking | Autorickshaws cutting lanes, hand-painted road signs |
| Sensor confusion | Missing lane markings, unmarked speed bumps |
| Animal blindness | Cows, dogs, camels as static road obstacles |
| Weather failure | Monsoon rain, dust storms, unlit night roads |
| Intersection deadlock | Unregulated multi-way junctions |

> **The bottleneck isn't compute power — it's the absence of India-specific, edge-case-rich training data.**

Western open datasets (nuScenes, Waymo, KITTI) contain essentially zero representation of Indian road conditions.

---

## The Solution — Phone as the Edge Node

Instead of dedicated hardware, we turn every Android phone into an ADAS sensor:

- **Camera** — High-resolution sensor already built in
- **NPU/GPU** — Runs quantized TFLite models at real-time frame rates
- **Connectivity** — Wi-Fi / LTE already present for selective cloud upload
- **Power** — Charged via car USB / wireless pad

This eliminates the need for a Raspberry Pi, ESP32, or any dedicated hardware — your daily driver phone **is** the edge node.

---

## System Architecture

### Full System — Edge to Cloud

```mermaid
flowchart TB
    classDef phone    fill:#1a1a2e,stroke:#3DDC84,stroke-width:2px,color:#3DDC84,font-weight:bold
    classDef camera   fill:#0f3460,stroke:#00E5FF,stroke-width:2px,color:#00E5FF
    classDef ml       fill:#16213e,stroke:#FF6F00,stroke-width:2px,color:#FF9800
    classDef overlay  fill:#0f3460,stroke:#E040FB,stroke-width:2px,color:#E040FB
    classDef cloud    fill:#1a1a2e,stroke:#4285F4,stroke-width:2px,color:#64B5F6
    classDef data     fill:#0d1b2a,stroke:#69F0AE,stroke-width:2px,color:#69F0AE
    classDef decision fill:#1a0a2e,stroke:#FF4081,stroke-width:2px,color:#FF8A80

    subgraph PHONE ["Android ADAS App — On-Device"]
        direction TB
        CAM["Rear Camera\nMIPI Sensor"]:::camera
        CX["CameraX\nImageAnalysis"]:::camera
        FA["FrameAnalyzer\nAnalysis Executor"]:::camera
        IE["InferenceEngine\nTFLite INT8 · YOLOv9-t @ 320px"]:::ml
        DET["Detection Results\nlabel · confidence · boundingBox"]:::ml
        OV["DetectionOverlay\nCompose Canvas · Transparent"]:::overlay
        PV["PreviewView\nFull-Screen Camera Feed"]:::camera
    end

    subgraph CLOUD ["Cloud Backend"]
        direction LR
        ING["Ingestion API"]:::cloud
        CONV["ConvLSTM\nTemporal Scorer"]:::cloud
        ANN["Annotation Store\n3D Scene Graphs"]:::data
        VLM["VLM Fine-tuning\nLoRA + Projection MLP"]:::data
        DASH["B2B SaaS\nDashboard"]:::cloud
    end

    CAM --> CX --> FA --> IE --> DET --> OV
    PV -. "rendered behind" .-> OV

    PHONE -- "Wi-Fi / LTE\nAnomaly clips only" --> ING
    ING --> CONV --> ANN --> VLM --> DASH
```

### On-Device Inference Pipeline

```mermaid
flowchart LR
    classDef hw     fill:#0f3460,stroke:#00E5FF,stroke-width:2px,color:#00E5FF
    classDef thread fill:#16213e,stroke:#FF9800,stroke-width:2px,color:#FF9800
    classDef infer  fill:#1a0a2e,stroke:#FF6F00,stroke-width:2px,color:#FF9800,font-weight:bold
    classDef ui     fill:#0f3460,stroke:#E040FB,stroke-width:2px,color:#E040FB
    classDef gate   fill:#1a1a2e,stroke:#FF4081,stroke-width:2px,color:#FF8A80

    CAM["Camera\nMIPI"]:::hw
    ANAL["ImageAnalysis\nuse-case"]:::hw
    PROXY["ImageProxy\nYUV_420_888"]:::thread
    BMP["Bitmap\nConversion\ntoBitmap"]:::thread
    INF["LiteRT\nInterpreter\nAnalysis Executor"]:::infer
    FILT{"Confidence\n≥ 0.30?"}:::gate
    OVER["DetectionOverlay\nCompose Canvas\nMain Thread"]:::ui
    DROP["Drop Frame"]:::gate

    CAM --> ANAL --> PROXY --> BMP --> INF --> FILT
    FILT -- Yes --> OVER
    FILT -- No --> DROP
```

### Cloud Anomaly Scoring Pipeline (design)

This is the target design. Ingestion, triage and scene graphs are built in [`cloud/`](cloud/README.md); the
ConvLSTM scorer is not in this repository.

```mermaid
flowchart TD
    classDef ingest fill:#0f3460,stroke:#4285F4,stroke-width:2px,color:#64B5F6
    classDef score  fill:#16213e,stroke:#FF6F00,stroke-width:2px,color:#FF9800
    classDef store  fill:#0d1b2a,stroke:#69F0AE,stroke-width:2px,color:#69F0AE
    classDef gate   fill:#1a0a2e,stroke:#FF4081,stroke-width:2px,color:#FF8A80

    UPLOAD["Anomaly Clip Upload\n.npz — frames + telemetry"]:::ingest
    LOAD["Load Clip\nCloudAnomalyScorer"]:::score
    CONV["ConvLSTM\nSequence Inference\n~500K params"]:::score
    SCORE{"Temporal\nScore ≥ 0.6?"}:::gate
    HIGH["HIGH Priority\nFast-track for annotation"]:::store
    LOW["STANDARD\nQueue for batch review"]:::store
    ANNOT["Annotation Store\n3D Scene Graphs + Labels"]:::store
    VLM["VLM Training Pipeline\nLoRA Fine-tuning"]:::store

    UPLOAD --> LOAD --> CONV --> SCORE
    SCORE -- Yes --> HIGH --> ANNOT
    SCORE -- No  --> LOW  --> ANNOT
    ANNOT --> VLM
```

---

## Android ADAS App

The app is written in **Kotlin with Jetpack Compose**. It is a single-activity application that:

1. Requests camera permission at runtime
2. Opens the rear camera full-screen via `CameraX PreviewView`
3. Takes the newest frame on a background executor via `CameraX ImageAnalysis`
4. Runs TFLite detection inference without blocking the UI thread
5. Draws colored bounding boxes on a transparent Compose Canvas overlay

### CameraX Pipeline

**[`AdasCameraScreen.kt`](android_app/app/src/main/java/com/example/adas/AdasCameraScreen.kt)**

Binds two CameraX use-cases simultaneously in a `LaunchedEffect`:

| Use-case | Purpose |
|----------|---------|
| `Preview` | Renders the live camera feed into a `PreviewView` |
| `ImageAnalysis` | Delivers `ImageProxy` frames to `FrameAnalyzer` |

```kotlin
val imageAnalysis = ImageAnalysis.Builder()
    .setResolutionSelector(ResolutionSelector.Builder()
        .setResolutionStrategy(ResolutionStrategy(Size(640, 480), FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
        .build())
    .setBackpressureStrategy(STRATEGY_KEEP_ONLY_LATEST) // drop stale frames
    .build()
    .also { it.setAnalyzer(executor, analyzer) }

cameraProvider.bindToLifecycle(lifecycleOwner, BACK_CAMERA, preview, imageAnalysis)
```

**[`FrameAnalyzer.kt`](android_app/app/src/main/java/com/example/adas/FrameAnalyzer.kt)**

Implements `ImageAnalysis.Analyzer`. Detection and lane sampling run one after the other on CameraX's
analysis executor, which always hands over the newest frame and drops stale ones. Event recording runs on
its own thread with a single waiting slot, so saving JPEGs never slows detection.

### Inference Engine

**[`InferenceEngine.kt`](android_app/app/src/main/java/com/example/adas/InferenceEngine.kt)**

Runs the bundled `adas_v2_int8.tflite`: YOLOv9-t, INT8, 320 px input, about 3 MB.

- **12 classes:** person, rider, car, truck, bus, motorcycle, bicycle, autorickshaw, animal, traffic_sign,
  traffic_light, vehicle_fallback.
- **CPU by default** (XNNPACK, 4 threads), with an optional GPU delegate. On a Galaxy A55 the engine takes
  23 ms per photo.
- **Thresholds:** 0.30 confidence, 0.45 IoU for NMS. `detectWithLowConfidence()` also returns boxes down to
  0.15 for trackers.
- **Model updates without a new build:** [`ModelLoader.kt`](android_app/app/src/main/java/com/example/adas/ModelLoader.kt)
  can load a model from the app's `files/models/` folder after checking its SHA-256.

```kotlin
data class Detection(
    val label: String,
    val confidence: Float,
    val boundingBox: RectF  // normalized [0,1] coordinates
)
```

### Detection Overlay

**[`DetectionOverlay.kt`](android_app/app/src/main/java/com/example/adas/DetectionOverlay.kt)**

A Compose `Canvas` composable layered over the `PreviewView`. On every new `List<Detection>` it draws:

- **Colored bounding box** — each class has a distinct color (Cyan = vehicle, Pink = person, Amber = motorcycle)
- **Corner accent marks** — tactical HUD-style corner brackets
- **Label badge** — filled rectangle with class name + confidence percentage

| Color | Classes |
|---|---|
| Pink | person, rider, bicycle, animal |
| Amber | motorcycle, car, autorickshaw |
| Cyan | truck, bus, vehicle_fallback |
| Green | traffic_sign, traffic_light |

> **Note:** The app works fully on the phone and needs no server. The optional server side lives in
> [`cloud/`](cloud/README.md): ingestion, triage, scene graphs and VLM fine-tuning scaffolds. The
> original Raspberry Pi Python pipeline and its ConvLSTM scorer are no longer part of this repository.

### Driver and Collision Features

| Feature | Code |
|---|---|
| Forward collision warning | [`fcw/`](android_app/app/src/main/java/com/example/adas/fcw) |
| Lane departure | [`lane/`](android_app/app/src/main/java/com/example/adas/lane) |
| Driver monitoring and drowsiness (front camera, face landmarks) | [`dms/`](android_app/app/src/main/java/com/example/adas/dms) |
| Spoken warnings | [`SpokenWarning.kt`](android_app/app/src/main/java/com/example/adas/SpokenWarning.kt), [`WarningSpeech.kt`](android_app/app/src/main/java/com/example/adas/WarningSpeech.kt) |
| Event clips and event log | [`rec/`](android_app/app/src/main/java/com/example/adas/rec), [`eventlog/`](android_app/app/src/main/java/com/example/adas/eventlog) |
| GPS speed and location tags | [`geo/`](android_app/app/src/main/java/com/example/adas/geo) |
| Link to an ADAS-Guard safety board | [`guard/`](android_app/app/src/main/java/com/example/adas/guard) |

### Car Data Features (OBD2, experimental)

**[`ObdFeatures.kt`](android_app/app/src/main/java/com/example/adas/ObdFeatures.kt)** · Settings → "Car data features · Experimental"

Six switches, all **off by default**. With all of them off the app behaves as before.

| Switch | What it does |
|---|---|
| Camera check | From 10 km/h (real OBD speed only): if the picture stays even or unchanged for 1.5 s, the app says CAMERA COVERED or CAMERA PICTURE FROZEN and stops the heartbeat to the ADAS-Guard board, so the board itself raises the alarm. Clears after 0.5 s of a normal, changing picture. A half-covered lens is not detected, heavy blur not reliably. |
| Following gap | Distance to the vehicle ahead divided by speed, in seconds, from 30 km/h and up to 6 s. Uses GPS speed if the car sends none. The camera distance is a rough estimate: information, not a warning. |
| Hard braking clips | During a drive, about 0.4 g or more, measured from real OBD speed, saves one clip through the event recorder, then pauses for 20 s. A collision warning keeps its own clip. |
| Windscreen fog | Cabin temperature and humidity from the ADAS-Guard board plus outside temperature from the car. Shows nothing if the car does not report it. |
| Car health | Engine temperature, battery voltage and stored fault codes. Does not guess causes. |
| Throttle reminder | Adds words to a collision warning that is already showing while the throttle is still pressed. Cannot hide or delay one. It reads the throttle valve, not the pedal, so it may be wrong on diesel cars. |

- Simulated OBD data never triggers a real warning, and what these features show from it is marked SIM. While the simulator runs, collision and lane warnings use the GPS speed only.
- Windscreen fog and Car health need extra requests (`ATDPN` once, `0146`, `ATRV`, `0101`, and `03` if there are codes), sent only while one of the two is on: about one every 10 s, in place of another request, so speed is asked for as often as before. One that fails twice in a row is dropped until the car reconnects.
- [`tools/camera_check/camera_check.py`](tools/camera_check/camera_check.py) runs the same rules on saved event clips: `python tools/camera_check/camera_check.py <folder> --speed 30` (add `--fps <n>` for plain folders of JPEGs). 65 of our own daytime clips (not in this repository; 6863 frames, speed assumed to be 30 km/h) gave no false alarm. No real night or tunnel footage has been checked.
- Tested with JVM unit tests, a scripted adapter, and (build `a8aa642`) on a phone with simulated speed and the ADAS-Guard board: each switch alone and all six together. **The OBD adapter has not been tested with the app in a car.** For the first drive use [CAR_TEST_CHECKLIST.md](CAR_TEST_CHECKLIST.md): a second person does the checks, never the driver.

---

## ESP32-P4-EYE Firmware (Archived)

An intermediate hardware exploration — a FreeRTOS/C++ firmware scaffold for the ESP32-P4-EYE microcontroller. Archived in `esp32_firmware/` for reference.

| File | Role |
|------|------|
| `main.cpp` | `app_main()` entry point — spawns FreeRTOS tasks |
| `camera_task.cpp` | MIPI-CSI camera capture stub |
| `inference_task.cpp` | ESP-DL TFLite inference stub |
| `h264_encoder_task.cpp` | Hardware H.264 encoder / rolling buffer stub |
| `can_obd_task.cpp` | TWAI (CAN bus) OBD-II communication stub |
| `kalman_tracker.cpp` | C++ Kalman filter implementation |
| `yolov8_quantization_guide.md` | Steps to convert `.pt` → INT8 `.tflite` for ESP-DL |

> The ESP32-P4 architecture was superseded by the Android app, which provides superior processing power, camera quality, and connectivity with zero additional hardware cost.

---

## Build from Source

### Prerequisites

| Tool | Version | Purpose |
|------|---------|---------|
| JDK | 17+ | Gradle build system |
| Android SDK | API 36 | Build target |

### Steps

```bash
# 1. Clone the repo
git clone https://github.com/sushant-mishra-dtu/ADAS.git
cd ADAS/android_app

# 2. Build the debug APK
./gradlew assembleDebug

# APK output:
# app/build/outputs/apk/debug/app-debug.apk

# 3. Install directly (device must be connected via ADB)
./gradlew installDebug
```

On first build, Gradle will automatically download all dependencies (CameraX, TFLite, Accompanist). This takes ~2–3 minutes.

---

## Install

> Works on any Android phone running **Android 7.0 (API 24) or higher**. There is no prebuilt APK in this
> repository, so build one first with the steps above.

**With ADB:** turn on Developer Options and USB debugging, connect the phone, then run:

```bash
adb install app/build/outputs/apk/debug/app-debug.apk
```

**Without ADB:** copy `app-debug.apk` to the phone, allow your file manager to install unknown apps, and tap
the file.

> **Debug build only.** For a release build, run `./gradlew assembleRelease` and sign with your keystore.

---

## Changing the Model

The app already ships with a trained detector, so this is only needed for your own model.

1. **Train and export.** [`training/README.md`](training/README.md) covers the v2 data, training and INT8
   export, and how to compare a new model with the one in the app.
2. **Replace the file** `android_app/app/src/main/assets/adas_v2_int8.tflite`. Keep the name, or change it in
   `InferenceEngine.kt`.
3. **Match the labels.** `assets/idd_labels.txt` lists the 12 classes in the order the model outputs them.

`InferenceEngine` reads the input and output shapes from the model, so NCHW and NHWC exports both work.

---

## Tech Stack

### Android App

| Component | Technology |
|-----------|-----------|
| Language | Kotlin 2.3 |
| UI | Jetpack Compose |
| Camera | CameraX 1.4.2 (Preview + ImageAnalysis) |
| ML Inference | LiteRT (TensorFlow Lite) 1.4.2, optional GPU delegate |
| Face landmarks | ML Kit Face Mesh 16.0.0-beta3 |
| Concurrency | CameraX analysis executor + Kotlin Coroutines |
| Permissions | Accompanist Permissions 0.37 |
| Build System | Gradle 9.1 + AGP 9.0 |
| Min SDK | API 24 (Android 7.0) |
| Target SDK | API 36 |

### Model Tooling (PC, one-time)

| Component | Technology |
|-----------|-----------|
| v2 training and export (the model in the app) | LibreYOLO YOLOv9-t → INT8 TFLite (`training/train_v2.py`, `training/export_libreyolo.py`) |
| v1 export (earlier model) | Ultralytics YOLOv8 Nano → TFLite (`export_model.py`) |
| Verification | `check_tflite_scale.py` (TFLite output sanity check) |

> **License note (v1 tooling):** Ultralytics YOLOv8 is **AGPL-3.0**. Fine for this project's
> non-commercial v1; any commercial v2 needs an Ultralytics Enterprise License or a
> permissively-licensed detector. The Ultralytics dependency is isolated to `train.py` and
> `export_model.py` (the data-conversion step and YOLO label format are framework-agnostic),
> so the swap is a small, contained change — see the [Commercial firewall](#roadmap).

---

## Roadmap

- [x] **Phase 1 — Python Edge MVP** *(Complete)*
  - [x] Threaded OpenCV capture with ring buffer
  - [x] YOLOv8 Nano inference + active learning uncertainty scoring
  - [x] OBD-II telemetry simulation (10 Hz mock)
  - [x] Memory-safe pipeline with GC and resource monitoring

- [x] **Phase 1.5 — Advanced Edge Intelligence** *(Complete)*
  - [x] Multi-object Kalman tracker with persistent IDs
  - [x] Trajectory anomaly detection (erratic motion scoring)
  - [x] Adaptive threshold with automatic environment classification
  - [x] Rolling clip buffer for temporal context capture
  - [x] ConvLSTM spatio-temporal anomaly scorer (cloud-side)
  - [x] 78 automated tests with full coverage

- [x] **Phase 2 — Android ADAS App** *(Complete)*
  - [x] Native Android app (Kotlin + Jetpack Compose)
  - [x] Full-screen CameraX rear camera preview
  - [x] Asynchronous background inference pipeline (Coroutines)
  - [x] TensorFlow Lite inference engine scaffold
  - [x] Real-time transparent bounding box overlay with class colors
  - [x] Runtime camera permission gating
  - [x] Debug APK built and ready to install

- [ ] **Phase 3 — Real Model Integration** *(model live on-device; car test left)*
  - [x] YOLOv8n `.tflite` fine-tuned on the India Driving Dataset (IDD) — 12 India-
        specific classes; integrated and **verified on a Galaxy A55** (autorickshaw
        detected @ 92%, a class stock COCO cannot output)
  - [x] INT8 quantization + release build for speed — 12–15 FPS on a Galaxy A55
        (up from ~5 FPS debug/float32; 3.2 MB model, confidence threshold retuned
        0.40 → 0.30 for quantized score compression)
  - [x] OBD-II Bluetooth integration via ELM327 adapter — speed-first slice
        (PID 010D → HUD + speed-aware alerts). Classic Bluetooth adapters: pair in the
        phone's settings first (PIN 1234 or 0000). Bluetooth LE adapters: found by scan,
        with GATT auto-discovery. Built-in bench simulator; **verified on-device via
        simulator**, and the ELM327 session in unit tests against a scripted adapter
        (real-adapter run pending; further PIDs are one-line additions)
  - [x] GNSS geolocation tagging on each anomaly packet — live HUD readout, tags
        every upload, and doubles as HUD speed fallback (GPS speed-over-ground);
        **verified on-device**
  - [x] Selective Wi-Fi / LTE upload to cloud ingestion API — Wi-Fi-gated JSON
        `AnomalyPacket` POST plus JPEG event clips; **verified end-to-end** against
        `cloud/ingestion` on 14 December 2026
  - [x] v2 detector (YOLOv9-t, MIT) trained on open road photos, in the app since
        18 December 2026: AP50 0.468 against 0.180 for v1 on the same 1,966 photos. The
        photo set favours v2; see [the limits](training/README.md#result-the-model-in-the-app-since-18-december-2026)
  - [ ] Drive test with a real OBD adapter in a car
  - [ ] Night and tunnel footage checks

---

> ### ⚠️ Commercial firewall — v1 (research) → v2 (commercial)
>
> **Update, 18 December 2026:** the app now bundles a v2 detector (YOLOv9-t, MIT) trained on open
> road photos whose licences allow commercial use with credit. See the
> [results and limits](training/README.md#result-the-model-in-the-app-since-18-december-2026). The
> text below describes v1.
>
> Everything above was built on the **v1 model, fine-tuned on the India Driving Dataset
> (IDD)**, licensed for **non-commercial research use only** (see
> [DATASET_LICENSE.md](DATASET_LICENSE.md)). **Every phase below is commercial and so
> cannot use the v1 model.**
>
> **Go-to-market — license the pipeline, not the model.** The commercial offering is the
> **method + pipeline + engineering know-how**, not the IDD-trained weights. A partner
> (OEM / fleet / insurer) brings their **own** road data; the pipeline
> ([`idd_to_yolo.py`](training/idd_to_yolo.py) → [`train.py`](training/train.py) →
> [`export_model.py`](export_model.py)) trains a **v2 model on that data**, which is
> cleanly theirs to commercialize. The IDD dataset and the v1 `.tflite` never change
> hands, so the non-commercial license is never triggered.
>
> Two hard rules for any commercial v2 build:
> 1. **Train from stock `yolov8n.pt`, never from the IDD `best.pt`** — fine-tuning off the
>    IDD checkpoint would make the result an IDD derivative and drag the non-commercial
>    license back in.
> 2. **Ultralytics YOLOv8 is AGPL-3.0.** Commercial use needs an
>    [Ultralytics Enterprise License](https://www.ultralytics.com/license) (the partner's to
>    procure) **or** a swap to a permissively-licensed detector. The pipeline isolates
>    Ultralytics to two thin scripts, so the swap is a small, contained change.

- [ ] **Phase 4 — Cloud Platform** *(commercial launch requires the v2 model; the
      infrastructure below is model-agnostic and already scaffolded — see
      [`cloud/README.md`](cloud/README.md))*
  - [ ] **Train v2 on commercial-use data** — a first v2 trained on open photos is in the
        app; a partner's own road data is still needed for a product. Partner supplies
        road data (or self-collect / commercially license); train via
        [`training/train_v2.py`](training/train_v2.py), which **enforces the firewall
        in code** (refuses IDD weights/data, writes a provenance manifest)
  - [x] Data lake ingestion pipeline — `cloud/ingestion/` v0: multi-tenant API-key
        auth, SQLite + JSONL lake, query filters; **verified live phone→cloud**
        (production path: S3/GCS + Postgres)
  - [x] 3D scene graph annotation pipeline — `cloud/scene_graph/` v0: packets →
        ego/road-user graphs + risk tags; geometric (3D) relations slot in once
        clip/bbox upload ships
  - [x] VLM fine-tuning infrastructure (LoRA + Projection MLP) — `cloud/vlm/` v0:
        frozen-backbone adapter training, smoke-tested end-to-end on real lake data
        (real VLM checkpoint drops in behind the same interfaces)
  - [x] B2B SaaS dashboard for OEM customers — v0: tenant-scoped live dashboard
        with per-tenant API keys and filtering (production path: OIDC, real SaaS
        hosting)

- [ ] **Phase 5 — Consumer & Scale** *(requires v2 model)*
  - [ ] DePIN tokenomics (data contribution rewards)
  - [ ] Usage-based insurance API integration
  - [x] Driver drowsiness detection (face landmarks) — in the app
  - [x] Spoken forward collision warnings — in the app
  - [ ] Fleet management portal
  - [ ] Multi-market expansion (Southeast Asia, Africa, LATAM)

---

## Repository Structure

```
ADAS/
├── android_app/                  # The Android app
│   └── app/src/
│       ├── main/java/com/example/adas/
│       │   ├── MainActivity.kt, AdasCameraScreen.kt, AdasViewModel.kt
│       │   ├── FrameAnalyzer.kt, InferenceEngine.kt, ModelLoader.kt
│       │   ├── DetectionOverlay.kt, SettingsSheet.kt, HUD and event log screens
│       │   ├── fcw/ lane/ dms/ reaction/            # warnings and driver monitoring
│       │   ├── obd/ gap/ braking/ carhealth/ fog/   # car data features
│       │   ├── camcheck/ guard/ geo/                # camera check, safety board, GPS
│       │   └── rec/ eventlog/ upload/ narrate/      # event clips, log, upload
│       ├── main/assets/          # adas_v2_int8.tflite, idd_labels.txt
│       └── test/                 # JVM unit tests
├── cloud/                        # Optional server side: ingestion, triage, scene_graph, vlm, tests
├── training/                     # Dataset preparation, training, export, model comparison
├── tools/camera_check/           # Run the camera check rules on saved clips
├── esp32_firmware/               # ESP32-P4 C++ firmware (archived)
├── export_model.py               # v1 YOLOv8n → TFLite export
├── check_tflite_scale.py         # TFLite output sanity check
├── CAR_TEST_CHECKLIST.md         # First drive with an OBD adapter
├── DATASET_LICENSE.md            # Data and model licences, credits
└── requirements.txt
```

---

## Contributors

**[Sushant Mishra](https://github.com/sushant-mishra-dtu)** founded ADAS and is its lead developer and primary contributor. He built the Android camera and detection pipeline, fine-tuned the model for Indian roads, and integrated the cloud service and ADAS-Guard.

**[Shiven Taparia](https://github.com/shiventaparia)** implemented [spoken warnings in the Android app](https://github.com/sushant-mishra-dtu/ADAS/pull/2) for collision risks, lane departures and driver monitoring. He also wrote tests for warning priority, duplicate suppression and how the app handles stale or untrusted Guard status.

**[Janvi Gahlot](https://github.com/jazzz7468-eng)** contributed Android UI updates and early work on Kalman tracking and adaptive thresholds.

---

## License

**Code:** MIT.

**Detector in the app (v2):** YOLOv9-t trained with LibreYOLO (MIT) on photos from ThirdEye Labs, UVH-26 (AIM @
IISc), COCO and Open Images. Their licences allow commercial use with credit; keep the credits listed in
[DATASET_LICENSE.md](DATASET_LICENSE.md) with the model.

**Earlier v1 model:** The Phase 3 model was fine-tuned on the
[India Driving Dataset (IDD)](https://idd.insaan.iiit.ac.in/), licensed for
**non-commercial research use only**. The resulting `yolov8n.tflite` is a derivative
of IDD and is therefore **non-commercial / research-use only — NOT covered by the MIT
license above**. Cite IDD (Varma et al., WACV 2019) in any work that uses it, do not
redistribute the dataset, and blur faces / license plates in any published sample
images. Full terms and the code-vs-model split are in
[DATASET_LICENSE.md](DATASET_LICENSE.md).

> ⚠️ **Commercialization:** the commercial roadmap (B2B SaaS, DePIN, insurance) **cannot**
> use the IDD-trained model. The intended path is to **license the pipeline** to a partner
> who trains a **v2 model on their own data** (from stock weights, not the IDD checkpoint).
> Note that **Ultralytics YOLOv8 is AGPL-3.0** — commercial use requires an Ultralytics
> Enterprise License or a permissive-detector swap. See the [Commercial firewall](#roadmap).

---

<div align="center">

**Making India's roads safer, one edge case at a time.**

</div>
