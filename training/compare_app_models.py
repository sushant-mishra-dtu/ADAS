#!/usr/bin/env python3
"""
compare_app_models.py - Score .tflite detectors on the same photos, the way the app runs them.

    python compare_app_models.py /path/to/valid old.tflite new.tflite

The folder needs COCO labels in _annotations.coco.json with the app's class names. Photos made by
prepare_v2_data.py are also reported per source. Needs numpy, opencv, pycocotools and either
ai-edge-litert or tensorflow.

The result says which model fits these labels better. Labels drawn by a model, such as those on the
dashcam photos, favour whichever detector was trained on that model's labels.
"""
import argparse
import contextlib
import csv
import io
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import cv2
import numpy as np

SIZE = 320  # the app's input size
NMS_IOU = 0.45  # InferenceEngine.DEFAULT_IOU_THRESHOLD
MIN_SCORE = 0.01  # far below the app's own thresholds, as average precision needs the whole curve
MAX_BOXES = 100
CLASSES = (Path(__file__).resolve().parents[1] / "android_app/app/src/main/assets/idd_labels.txt").read_text().split()


def letterbox(image: np.ndarray) -> tuple[np.ndarray, float, int, int]:
    """The photo centred on grey at the model's size, with what is needed to undo it."""
    height, width = image.shape[:2]
    scale = min(SIZE / width, SIZE / height)
    w, h = max(1, round(width * scale)), max(1, round(height * scale))
    left, top = (SIZE - w) // 2, (SIZE - h) // 2
    canvas = np.full((SIZE, SIZE, 3), 114, np.uint8)
    canvas[top:top + h, left:left + w] = cv2.resize(image, (w, h), interpolation=cv2.INTER_LINEAR)
    return canvas, scale, left, top


def detections(output: np.ndarray, scale: float, left: int, top: int) -> list[tuple[int, float, list[float]]]:
    """(class, score, [x, y, w, h] in photo pixels) from one raw model output."""
    rows = output[0] if output.shape[2] == 4 + len(CLASSES) else output[0].T
    scores, classes = rows[:, 4:].max(1), rows[:, 4:].argmax(1)
    keep = scores >= MIN_SCORE
    rows, scores, classes = rows[keep], scores[keep], classes[keep]
    size = rows[:, 2:4] * SIZE / scale
    corner = (rows[:, :2] * SIZE - (left, top)) / scale - size / 2
    boxes = np.concatenate((corner, size), 1)
    found = []
    for c in np.unique(classes):
        own = np.flatnonzero(classes == c)
        for i in np.ravel(cv2.dnn.NMSBoxes(boxes[own].tolist(), scores[own].tolist(), MIN_SCORE, NMS_IOU)).astype(int):
            found.append((int(c), float(scores[own[i]]), boxes[own[i]].tolist()))
    return sorted(found, key=lambda d: -d[1])[:MAX_BOXES]


def interpreter(model: str, threads: int):
    try:
        from ai_edge_litert.interpreter import Interpreter
    except ImportError:
        from tensorflow.lite import Interpreter
    net = Interpreter(model, num_threads=threads)
    net.allocate_tensors()
    return net


def predict(model: str, folder: Path, images: list[dict], threads: int) -> list[tuple[int, int, float, list[float]]]:
    net = interpreter(model, threads)
    inputs, outputs = net.get_input_details()[0], net.get_output_details()[0]
    if inputs["dtype"] != np.float32 or len(outputs["shape"]) != 3 or 4 + len(CLASSES) not in outputs["shape"][1:]:
        sys.exit(f"{model} does not have the app's input and output.")
    planar = inputs["shape"][1] == 3

    def load(image):
        return letterbox(cv2.cvtColor(cv2.imread(str(folder / image["file_name"])), cv2.COLOR_BGR2RGB))

    found = []
    with ThreadPoolExecutor(4) as pool:
        for start in range(0, len(images), 64):
            group = images[start:start + 64]
            for image, (canvas, scale, left, top) in zip(group, pool.map(load, group)):
                tensor = canvas[None].astype(np.float32) / 255
                net.set_tensor(inputs["index"], tensor.transpose(0, 3, 1, 2) if planar else tensor)
                net.invoke()
                for c, score, box in detections(net.get_tensor(outputs["index"]), scale, left, top):
                    found.append((image["id"], c, score, box))
    return found


def average_precision(truth, found, image_ids: list[int]) -> dict[str, float | None]:
    """AP at IoU 0.5 for each class that is labelled in these photos."""
    from pycocotools.cocoeval import COCOeval

    ids = {c["name"]: c["id"] for c in truth.loadCats(truth.getCatIds())}
    results = [{"image_id": i, "category_id": ids[CLASSES[c]], "bbox": box, "score": score}
               for i, c, score, box in found if CLASSES[c] in ids]
    with contextlib.redirect_stdout(io.StringIO()):
        check = COCOeval(truth, truth.loadRes(results), "bbox")
        check.params.imgIds = image_ids
        check.params.iouThrs = np.array([0.5])
        check.evaluate()
        check.accumulate()
    precision = check.eval["precision"][0, :, :, 0, 2]  # recall steps x classes
    names = {c["id"]: c["name"] for c in truth.loadCats(check.params.catIds)}
    return {names[c]: float(precision[:, k].mean()) for k, c in enumerate(check.params.catIds) if precision[0, k] > -1}


def main() -> None:
    ap = argparse.ArgumentParser(description="Score the app's .tflite detectors on the same labelled photos")
    ap.add_argument("folder", type=Path, help="Photos with _annotations.coco.json")
    ap.add_argument("models", nargs="+")
    ap.add_argument("--csv", type=Path, help="Also write the table here")
    ap.add_argument("--threads", type=int, default=4)
    args = ap.parse_args()

    from pycocotools.coco import COCO

    with contextlib.redirect_stdout(io.StringIO()):
        truth = COCO(str(args.folder / "_annotations.coco.json"))
    images = truth.loadImgs(truth.getImgIds())
    found = [predict(model, args.folder, images, args.threads) for model in args.models]
    if not all(found):
        sys.exit("A model found nothing at all.")

    sources = {"all photos": ""}
    prefixes = {i["file_name"].split("_")[0] for i in images if "_" in i["file_name"]}
    if prefixes <= {"dash", "uvh", "coco", "oi"}:
        sources |= {p: p + "_" for p in sorted(prefixes)}
    rows = []
    for source, prefix in sources.items():
        ids = [i["id"] for i in images if i["file_name"].startswith(prefix)]
        scores = [average_precision(truth, f, ids) for f in found]
        print(f"\n{source}: {len(ids)} photos, AP at IoU 0.5")
        for name in [c for c in CLASSES if c in scores[0]] + ["mean"]:
            values = [float(np.mean(list(s.values()))) if name == "mean" else s[name] for s in scores]
            boxes = len(truth.getAnnIds(ids, truth.getCatIds(catNms=[] if name == "mean" else [name])))
            rows.append([source, name, boxes, *(round(v, 3) for v in values)])
            print(f"  {name:17}{boxes:7} boxes " + "".join(f"{v:9.3f}" for v in values))
    if args.csv:
        with open(args.csv, "w", newline="", encoding="utf-8") as f:
            csv.writer(f).writerows([["photos", "class", "boxes", *(Path(m).name for m in args.models)], *rows])


if __name__ == "__main__":
    main()
