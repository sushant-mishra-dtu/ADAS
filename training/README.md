# Phase 3 — Fine-tune YOLOv8n for Indian roads (IDD)

Stock COCO `yolov8n` has no `autorickshaw`, `rider`, `animal`, or `vehicle_fallback`
classes — the exact India-specific road users this app exists to flag. Phase 3
fine-tunes YOLOv8n on the **India Driving Dataset (IDD Detection)** and swaps the
result into the Android app.

Pipeline: **IDD (VOC) → YOLO format → fine-tune → TFLite → verify → app assets**.

Compute target: local **AMD Radeon RX 7700 XT** via **PyTorch-ROCm in WSL2**.

---

## 0. One-time environment (WSL2 Ubuntu) — ✅ DONE (2026-07-01)

**Already built and GPU-verified** — venv at `~/adas-train` (WSL-native ext4), torch
`2.10.0+rocm7.2.4` reporting `is_available: True` on the RX 7700 XT with a passing GPU
matmul. To use it in a fresh shell, just:
`source ~/adas-train/bin/activate && source training/env.sh`. Re-run the steps below
only if you need to rebuild the venv.

The **system-level ROCm stack is machine-wide** (installed for the Commentator project:
ROCm 7.2.4 + `rocdxg` routing to the GPU via `/dev/dxg`) — **we do not reinstall it.**
The ADAS venv is *separate* and reuses the same AMD wheel source + env vars (do NOT
install into the Commentator's `ai_engine/.venv` — that project pins its deps).

```bash
# In WSL2 Ubuntu 24.04:
cd "/mnt/c/Users/MANISH KUMAR/Desktop/Engineering Projects and Learning/ADAS"
python3 -m venv ~/adas-train && source ~/adas-train/bin/activate   # WSL-native FS (fast), NOT in-project

# torch/torchvision from AMD's FLAT wheel repo — use --find-links, NOT --index-url
# (--index-url 404s on this layout). Pin the +rocm builds so PyPI can't clobber them.
pip install --find-links https://repo.radeon.com/rocm/manylinux/rocm-rel-7.2.4/ \
    torch==2.10.0 torchvision==0.25.0

pip install -r requirements.txt        # ultralytics, tensorflow, numpy, Pillow

# The GPU is only visible with the gfx spoof + DXG detection env vars:
source training/env.sh
python -c "import torch; print(torch.cuda.is_available(), torch.cuda.get_device_name(0))"
# -> True  AMD Radeon RX 7700 XT   (reported through the CUDA API; Ultralytics uses that)
```

**Always `source training/env.sh` in the shell before running `train.py`** — it sets
`HSA_OVERRIDE_GFX_VERSION=11.0.0` (presents the gfx1101 7700 XT as a supported gfx1100)
and `HSA_ENABLE_DXG_DETECTION=1` (routes HSA to `/dev/dxg`; required on ROCm < 7.13).
Without them `torch.cuda.is_available()` is `False` and training silently falls to CPU.
If the GPU still isn't found, re-run the Commentator's `ai_engine/setup_rocm_wsl.sh`
(idempotent) to repair the system ROCm layer. `--device cpu` works as a slow fallback.

## 1. Get the data

Download **IDD Detection** from https://idd.insaan.iiit.ac.in/ (free, registration
required — it's citable in the thesis). Extract `IDD_Detection.tar.gz`; you should
get a folder with `JPEGImages/`, `Annotations/`, and `ImageSets/Main/`.

> **License:** IDD is **non-commercial research use only**. Do not commit or
> redistribute the dataset or the converted `idd_yolo/` copy (both git-ignored). The
> resulting model inherits this restriction. See [DATASET_LICENSE.md](../DATASET_LICENSE.md).

## 2. Convert IDD (VOC) → YOLO

```bash
python training/idd_to_yolo.py \
    --idd-root /path/to/IDD_Detection \
    --out datasets/idd_yolo \
    --symlink            # omit if the dataset lives on /mnt/c (Windows FS)
```

Produces `datasets/idd_yolo/{images,labels}/{train,val}/`, plus `data.yaml` and
`classes.txt`. It prints the per-class box counts and warns about any IDD class
name it didn't map (extend `IDD_TO_YOLO` in the script if you want those).

**The 12 output classes (order is fixed — it defines the model's class IDs):**

```
0 person   1 rider   2 car    3 truck   4 bus    5 motorcycle
6 bicycle  7 autorickshaw     8 animal  9 traffic_sign
10 traffic_light   11 vehicle_fallback
```

## 3. Fine-tune

```bash
python training/train.py --data datasets/idd_yolo/data.yaml --epochs 100
```

`--imgsz` defaults to **320** to match `INPUT_SIZE` in `InferenceEngine.kt` — do
not change one without the other. Best weights land at
`runs/detect/idd_yolov8n/weights/best.pt`.

## 4. Export to TFLite + verify

```bash
python export_model.py --model runs/detect/idd_yolov8n/weights/best.pt --imgsz 320
# add --int8 (needs a calibration set) once accuracy is confirmed, for speed.

python check_tflite_scale.py     # confirm cx/cy/w/h still print in ~[0,1]
```

`export_model.py` auto-copies the result to
`android_app/app/src/main/assets/yolov8n.tflite`. **Never re-introduce a
`/INPUT_SIZE` divide in `parseOutput()`** — the export stays normalized to [0,1].

To use an IDD model again, point `BUNDLED_MODEL_FILENAME` in `InferenceEngine.kt` at it, set the
confidence limit back to 0.40, and restore the IDD credit in the app.

## 5. Wire the new model into the app  ⚠️ REQUIRED

The retrained model has **12 classes, not 80**, so the app's hardcoded shapes and
labels must change or every detection will be mislabeled / misparsed:

- **`assets/coco_labels.txt`** — replace its contents with
  `datasets/idd_yolo/classes.txt` (the 12 names, in order).
- **`InferenceEngine.kt`**:
  - `NUM_CLASSES = 80` → `12`.
  - The output buffer `Array(1) { Array(84) { FloatArray(NUM_ANCHORS) } }` — the
    `84` is `4 + 80`; with 12 classes it becomes `4 + 12 = 16`. Update it (and the
    doc comment) to match the new export's output shape.
  - Re-check `NUM_ANCHORS` against the export: for `imgsz=320` it's 2100.
- **`AdasViewModel.kt`** alert logic uses COCO names (`dog`/`cat`, etc.). Update
  `dangerLabels`/`cautionLabels` to the new set — e.g. `animal` replaces
  `dog`/`cat`, and consider adding `autorickshaw`/`rider`.
- **IDD attribution (license-required):** add a visible IDD credit in the app
  (about / settings screen) — the IDD license requires attribution for "other media"
  once the IDD-trained model ships. Link to https://idd.insaan.iiit.ac.in/. See
  [DATASET_LICENSE.md](../DATASET_LICENSE.md).

## 6. Re-verify on device (Phase 1 loop)

Rebuild in WSL (`bash gradlew assembleDebug`), install via Windows `adb`, point at
Indian traffic. **Acceptance:** measurably better detection on India-specific
hazards (autorickshaws, animals, two-wheeler swarms) than stock COCO.

---

# v2 detector on Google Colab

The steps above train the research model on IDD. The commercial-track v2 model is YOLOv9-t
(MIT licence), trained by `train_v2.py --arch libreyolo`, and must never see IDD data or weights.

[train_v2_colab.ipynb](train_v2_colab.ipynb) runs it on a Colab GPU: in Colab choose
**File > Open notebook > Upload**, pick an L4 GPU, and run all cells. Set `DATASET` to
"smoke test" to check the whole chain with a generated dataset first.

## Open road photos: the default v2 dataset

[prepare_v2_data.py](prepare_v2_data.py) builds it from public sources that allow commercial use
with credit. It contains no IDD images, labels or weights.

| Source | Up to | Licence | Who drew the boxes |
|---|---|---|---|
| Delhi NCR dashcam frames, ThirdEye Labs | 12,000 | CC BY 4.0 | two models (see below) |
| UVH-26, Bengaluru traffic cameras, IISc | 5,000 | CC BY 4.0 | people for vehicles, a model for the rest |
| COCO 2017, only photos whose licence allows commercial use | 6,000 | CC BY 4.0 labels | people |
| Open Images, for signs, lights and cattle | 4,500 | CC BY 4.0 labels, CC BY 2.0 photos | people, gaps filled by a model |

- **The dashcam dataset's own labels are not used.** They were made by a detector of unknown origin
  whose class names match IDD's. IISc's RT-DETRv2-X (Apache-2.0) and LibreYOLO9c (MIT) label the
  frames instead. That makes the score on dashcam frames a measure of agreement with those two
  models, not of true accuracy. The vehicle scores on UVH-26 and all scores on COCO are against
  boxes drawn by people.
- **Weak classes to expect:** `traffic_sign` (unlabelled in the Indian sources) and
  `vehicle_fallback` (very few examples).
- **Credit is required.** The build writes `ATTRIBUTION.csv` and `sources.json`; keep both with the model.
- The dashcam frames come from a public copy of the original dataset. Its image files have the same
  SHA-256 as the original's, which asks for a free sign-in.

Colab deletes its disk when a session ends, so the notebook passes two options that also
work on any other interruptible machine:

- `--output-dir` puts checkpoints on storage that survives, such as mounted Google Drive.
- `--resume` continues from `weights/last.pt` there, or starts fresh if there is none. It only
  accepts a checkpoint whose `provenance.json` matches the run, so an IDD-derived
  checkpoint cannot be slipped in. Without it, existing progress is never overwritten.

The last step runs [export_libreyolo.py](export_libreyolo.py), which writes `adas_v2_int8.tflite`
and `labels.txt`. The file has the input, output and class order the app already reads, so it can
replace the bundled `adas_v2_int8.tflite` in the app's assets without a code change. Read
"Choosing the confidence limit" below before shipping one.

Training pads photos in the centre, as the app does. LibreYOLO pads at the bottom and right by
default, so `train_v2.py` sets this and the export refuses a checkpoint trained without it.

## Result: the model in the app since 18 December 2026

`open_road_v1` is YOLOv9-t trained for 40 rounds on 27,472 photos (2 h 23 min on a Colab L4). Its credits,
sources, provenance and scores are in [open_road_v1](open_road_v1).

Both INT8 files were scored with [compare_app_models.py](compare_app_models.py) on the same 1,966 photos,
none of which were used for training (AP at IoU 0.5, 1 is perfect):

| Class | Old (YOLOv8n, IDD) | New (v2) | | Photos | Old | New |
|---|---|---|---|---|---|---|
| car | 0.507 | 0.734 | | Delhi dashcam (800) | 0.283 | 0.409 |
| autorickshaw | 0.328 | 0.667 | | Bengaluru cameras (600) | 0.132 | 0.369 |
| animal | 0.171 | 0.624 | | COCO (300) | 0.183 | 0.480 |
| bus | 0.190 | 0.585 | | Open Images (266) | 0.193 | 0.436 |
| truck | 0.201 | 0.547 | | **All** | **0.180** | **0.468** |
| traffic_sign | 0.018 | 0.541 | | | | |
| motorcycle | 0.225 | 0.503 | | | | |
| rider | 0.223 | 0.446 | | | | |
| person | 0.210 | 0.402 | | | | |
| traffic_light | 0.024 | 0.331 | | | | |
| bicycle | 0.055 | 0.235 | | | | |

Read these numbers with care:

- **The comparison favours the new model.** It learned from the same sources these photos come from; the
  old one did not. The dashcam labels were also drawn by the models that labelled its training photos.
- The fairest rows are the vehicles on the Bengaluru photos, whose boxes were drawn by people: car 0.435
  to 0.806, autorickshaw 0.313 to 0.719, bus 0.052 to 0.600, truck 0.165 to 0.604. They are still the
  same kind of camera the new model trained on. No Indian dashcam photos labelled by people were tested.
- **E-rickshaws are often missed** by both models, and the new one called one a truck. This was seen in the photos; the labels mostly lack
  them too, so the scores do not show it.
- `vehicle_fallback` scores 0, and distant or night-time two-wheelers are often missed.

On a Galaxy A55 the app's engine takes 23 ms per photo, against 18 ms for the old model.

### Choosing the confidence limit

The app shows detections above `InferenceEngine.DEFAULT_CONFIDENCE_THRESHOLD`. The old model never scored above
0.50, so its limit of 0.40 does not suit the new one. On the same 1,966 photos:

| Model and limit | Objects found | Found, box over 1% of the photo | Wrong detections |
|---|---|---|---|
| Old at 0.40 | 22% | 38% | 23% |
| Old at 0.30 | 24% | 40% | 29% |
| New at 0.40 | 35% | 65% | 10% |
| **New at 0.30, in the app** | **41%** | **71%** | **15%** |
| New at 0.20 | 47% | 75% | 22% |

0.30 finds more and is wrong less often than the old model at 0.40. It was chosen on these photos, so expect slightly worse
elsewhere. Detections between 0.15 and the limit only keep an existing track alive.

A phone that has downloaded a model into `filesDir/models` keeps using that one, not the bundled file. An old
model served that way needs a `thresholds.json` with 0.40 for its classes.

## Lighter models timed on the phone

Same phone, runtime and settings, 17 December 2026. Each candidate was built with LibreYOLO 1.8.0
using random weights, 12 classes and a 320 px input, then converted with `litert-torch` 0.11.1 and
quantized to INT8. Times are the median of 40 runs of the model alone, without preprocessing or NMS.

| Model | Licence | INT8 | FP32 | Published COCO AP (input size) |
|---|---|---|---|---|
| YOLOX-Nano | Apache-2.0 | 10 ms | 28 ms | 25.8 (416) |
| PicoDet-S | Apache-2.0 | 13 ms | 25 ms | 27.1 (320) |
| YOLOv8n, in the app until 18 December | AGPL-3.0 | 17 ms | not timed | 37.3 (640) |
| PicoDet-M | Apache-2.0 | 21 ms | 47 ms | 30.9 (320) |
| YOLOv9-t (MIT version) | MIT | 27 ms | 58 ms | 38.3 (640) |
| PicoDet-L | Apache-2.0 | 28 ms | 70 ms | 32.9 (320) |
| YOLOX-Tiny | Apache-2.0 | 29 ms | 107 ms | 32.8 (416) |
| RTMDet-tiny | Apache-2.0 | 32 ms | 114 ms | 41.1 (640) |
| D-FINE-N | Apache-2.0 | 354 ms | 371 ms | 42.8 (640) |

AP values measured at different input sizes cannot be compared. DEIMv2 was left out because its
licence forbids commercial use. `--arch rfdetr` still works, but RF-DETR Nano took about 610 ms per
image on this phone, so it is not a model for live use there.

## Why YOLOv9-t

The models in reach were then scored at the app's 320 px on 4,900 COCO val2017 photos, with the
stock weights. Phone times are for the same INT8 files, as in the previous section.

| Model | AP, FP32 | AP, INT8 | Road users, FP32 | Road users, INT8 | Phone, INT8 |
|---|---|---|---|---|---|
| **YOLOv9-t, `export_libreyolo.py`** | 29.0 | **28.2** | 31.8 | **31.1** | 23 ms |
| YOLOv9-t, plain INT8 | 29.0 | 25.5 | 31.8 | 28.6 | 22 ms |
| PicoDet-L, plain INT8 | 27.1 | 26.3 | 30.3 | 30.2 | 29 ms |
| YOLOv8n, plain INT8 | 28.5 | 25.6 | 31.8 | 28.4 | 18 ms |
| RTMDet-tiny, plain INT8 | 29.3 | 14.2 | 31.3 | 16.7 | not timed |

Road users are person, bicycle, car, motorcycle, bus and truck. To check the
script, the same models were scored at 640 px: YOLOv9-t 38.3 and YOLOv8n 37.3 equal their published
scores, while PicoDet-L 40.6 and RTMDet-tiny 40.1 are 0.3 and 1.0 below theirs.

"Plain INT8" has INT8 convolutions and float box decoding. For YOLOv9-t that was not enough: values
in its last class layers reach about 480, so a fixed INT8 range turned a score of 0.95 into 0.50.
`export_libreyolo.py` lets those layers choose their range per image. The other models might gain
from similar care, which was not tried.

YOLOv9-t is as accurate as YOLOv8n without the AGPL licence, and fits the app as it is. PicoDet-L is
the one to try next if it is not accurate enough, but it stretches photos to a square where the app
pads them, so the app and the export would both have to change.

The exported file was also run inside the app's `InferenceEngine` on the Galaxy A55, with the stock
80-class weights. On 85 photos it took 24 ms per photo including preprocessing and NMS, against 18 ms
for the current model, and repeated 237 of the 243 objects found on a PC. None of this measures
accuracy on Indian roads.
