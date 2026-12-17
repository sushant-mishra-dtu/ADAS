#!/usr/bin/env python3
"""
export_libreyolo.py - Turn a YOLOv9-t trained with `train_v2.py --arch libreyolo`
into the INT8 .tflite the Android app loads.

    python export_libreyolo.py runs/road/weights/best.pt \
        --calibration /path/to/train/images --output-dir runs/road/tflite

The converter pins other library versions than training, so give it its own environment:

    pip install "libreyolo==1.8.0" "litert-torch==0.11.1" "litert-quantizer==0.12.0"

The file matches what InferenceEngine.kt reads, so the app needs no code change:

    input   [1, 3, 320, 320]      RGB in [0, 1], centred letterbox padded with 114
    output  [1, 4 + classes, N]   cx, cy, w, h in [0, 1], then class scores in [0, 1]

Convolutions are INT8. Box and score decoding stays in float: with everything in INT8
the stock model fell from 29.0 to 23.8 COCO AP at 320 px, and with float decoding to 25.5.
"""
import argparse
import random
import sys
from pathlib import Path

import cv2
import numpy as np
import torch

SIZE = 320  # must match the app
IMAGE_SUFFIXES = {".jpg", ".jpeg", ".png"}
# Converted ops that sit directly in the detection head, not inside one of its convolutions.
DECODE_OPS = r"(YOLO9Head_head|Anchor2Vec_[^/;]*|\.AppOutput);\d+|serving_default"


class AppOutput(torch.nn.Module):
    """LibreYOLO returns corners in pixels; the app wants centre and size in [0, 1]."""

    def __init__(self, net):
        super().__init__()
        self.net = net

    def forward(self, x):
        y = self.net(x)
        corner1, corner2 = y[:, :2] / SIZE, y[:, 2:4] / SIZE
        return torch.cat(((corner1 + corner2) / 2, corner2 - corner1, y[:, 4:]), 1)


def letterbox(path: Path) -> np.ndarray:
    """Prepare an image as preprocessBitmap() does in the app."""
    image = cv2.cvtColor(cv2.imread(str(path)), cv2.COLOR_BGR2RGB)
    height, width = image.shape[:2]
    scale = min(SIZE / width, SIZE / height)
    w, h = max(1, round(width * scale)), max(1, round(height * scale))
    left, top = (SIZE - w) // 2, (SIZE - h) // 2
    canvas = np.full((SIZE, SIZE, 3), 114, np.uint8)
    canvas[top:top + h, left:left + w] = cv2.resize(image, (w, h), interpolation=cv2.INTER_LINEAR)
    return canvas.transpose(2, 0, 1)[None].astype(np.float32) / 255


def load(checkpoint: str):
    from libreyolo import LibreYOLO

    model = LibreYOLO(checkpoint, device="cpu")
    if model.FAMILY != "yolo9":
        sys.exit(f"Only YOLOv9 checkpoints can be exported for the app, not {model.FAMILY}.")
    if model.letterbox_pad != "center":
        sys.exit("This checkpoint was not trained with the app's centred letterbox. Train it with train_v2.py.")
    model.model.head.export = True
    return AppOutput(model.model.float().eval()).eval(), [model.names[i] for i in range(len(model.names))]


def convert(net: torch.nn.Module, images: list[np.ndarray], output: Path) -> Path:
    """Write the INT8 model to output and return the float model it was made from."""
    import litert_torch
    from ai_edge_litert.interpreter import Interpreter
    from litert_quantizer import qtyping, quantizer, recipe, recipe_manager

    full = output.with_name(output.stem + "_fp32.tflite")
    litert_torch.convert(net, (torch.from_numpy(images[0]),)).export(str(full))
    steps = recipe_manager.RecipeManager()
    steps.load_quantization_recipe(recipe.static_wi8_ai8())
    steps.add_quantization_config(regex=DECODE_OPS, operation_name=qtyping.TFLOperationName.ALL_SUPPORTED,
                                  algorithm_key="no_quantize")
    signature, spec = next(iter(Interpreter(str(full)).get_signature_list().items()))
    int8 = quantizer.Quantizer(str(full), steps.get_quantization_recipe())
    statistics = int8.calibrate({signature: [{spec["inputs"][0]: image} for image in images]})
    output.unlink(missing_ok=True)  # the quantizer refuses to overwrite
    int8.quantize(statistics).export_model(str(output))
    return full


def run(model: Path, image: np.ndarray) -> np.ndarray:
    from ai_edge_litert.interpreter import Interpreter

    net = Interpreter(str(model))
    net.allocate_tensors()
    net.set_tensor(net.get_input_details()[0]["index"], image)
    net.invoke()
    return net.get_tensor(net.get_output_details()[0]["index"])


def found_again(original: np.ndarray, converted: np.ndarray) -> tuple[int, int]:
    """How many confident original predictions the converted model repeats in the same place."""
    sure = np.flatnonzero(original[0, 4:].max(0) > 0.4)
    same_class = original[0, 4:, sure].argmax(1) == converted[0, 4:, sure].argmax(1)
    close = np.abs(original[0, :4, sure] - converted[0, :4, sure]).max(1) < 0.05
    return int((same_class & close).sum()), len(sure)


def main() -> None:
    ap = argparse.ArgumentParser(description="Export a LibreYOLO YOLOv9-t checkpoint for the app")
    ap.add_argument("checkpoint")
    ap.add_argument("--calibration", required=True, help="Folder of training images, used to choose the INT8 ranges")
    ap.add_argument("--output-dir", required=True)
    ap.add_argument("--images", type=int, default=100, help="Number of calibration images")
    args = ap.parse_args()

    paths = sorted(p for p in Path(args.calibration).rglob("*") if p.suffix.lower() in IMAGE_SUFFIXES)
    if not paths:
        sys.exit(f"No images in {args.calibration}.")
    paths = random.Random(0).sample(paths, min(args.images, len(paths)))
    net, names = load(args.checkpoint)
    output = Path(args.output_dir) / "adas_v2_int8.tflite"
    output.parent.mkdir(parents=True, exist_ok=True)
    images = [letterbox(path) for path in paths]
    full = convert(net, images, output)
    (output.parent / "labels.txt").write_text("\n".join(names) + "\n", encoding="utf-8")

    error, kept, sure = 0.0, 0, 0
    for image in images[:20]:
        with torch.inference_mode():
            original = net(torch.from_numpy(image)).numpy()
        error = max(error, float(np.abs(run(full, image) - original).max()))
        a, b = found_again(original, run(output, image))
        kept, sure = kept + a, sure + b
    print(f"\nExported {output} ({output.stat().st_size / 1e6:.1f} MB) with {len(names)} classes")
    print(f"Float conversion: largest difference from the original {error:.5f}")
    print(f"INT8: repeats {kept} of {sure} confident predictions" if sure else
          "INT8: the original model made no confident predictions to compare")
    if error > 0.01:
        sys.exit("The converted model does not match the original. Do not use it.")


if __name__ == "__main__":
    main()
