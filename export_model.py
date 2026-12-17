"""
export_model.py — Export YOLOv8n to TFLite for Android ADAS App
================================================================
Run this script ONCE on your PC (NOT on the phone or Pi).

Requirements:
    pip install 'ultralytics<8.4.83'

Output:
    yolov8n_float32.tflite  ← copy this to android_app/app/src/main/assets/yolov8n.tflite

Usage:
    python export_model.py
    python export_model.py --fp16 --imgsz 480x288 --no-copy --version v2.0.1 --emit-manifest model.json

FP16 uses the legacy Ultralytics TFLite exporter. The LiteRT exporter used by
Ultralytics 8.4.83 and later does not support FP16 conversion.
"""

import argparse
import hashlib
import json
import re
import shutil
from pathlib import Path


def parse_imgsz(value: str) -> int | tuple[int, int]:
    """Parse a square side or WIDTHxHEIGHT into Ultralytics' size order."""
    match = re.fullmatch(r"([1-9][0-9]*)(?:x([1-9][0-9]*))?", value.lower())
    if match is None:
        raise argparse.ArgumentTypeError("expected a positive size or WIDTHxHEIGHT")
    width, height = match.groups()
    return (int(height), int(width)) if height else int(width)


def write_manifest(
    path: Path,
    model_path: Path,
    version: str,
    model_format: str,
    imgsz: int | tuple[int, int],
    labels: list[str],
) -> None:
    """Write the manifest for a model published as /models/files/<version>/model.tflite."""
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", version):
        raise ValueError("--version must be a URL-safe model version (e.g. v2.0.1)")
    height, width = (imgsz, imgsz) if isinstance(imgsz, int) else imgsz
    digest = hashlib.sha256()
    with model_path.open("rb") as model_file:
        for chunk in iter(lambda: model_file.read(1 << 20), b""):
            digest.update(chunk)
    manifest = {
        "version": version,
        "format": model_format,
        "downloadUrl": f"/models/files/{version}/model.tflite",
        "sha256": digest.hexdigest(),
        "inputWidth": width,
        "inputHeight": height,
        "labels": labels,
        "thresholds": {},
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")


def export_yolov8_tflite(
    model_name: str = "yolov8n.pt",
    imgsz: int | tuple[int, int] = 320,
    use_int8: bool = False,
    data: str | None = None,
    fraction: float = 1.0,
    use_fp16: bool = False,
    emit_manifest: Path | None = None,
    version: str | None = None,
) -> Path:
    """
    Download and export YOLOv8n to TFLite format.

    Parameters
    ----------
    model_name : str
        YOLOv8 model variant. 'yolov8n.pt' is the smallest/fastest.
    imgsz : int | tuple[int, int]
        A square side or a (height, width) pair in pixels.
    use_int8 : bool
        If True, produce an INT8 quantized model (faster on Android, ~4× smaller).
        Requires a calibration dataset (`data`) — set to False for a quick float32 export.
    data : str | None
        Dataset YAML used to calibrate INT8 quantization (e.g. the training
        data.yaml). Required when use_int8=True; ignored otherwise.
    fraction : float
        Fraction of the calibration set to use (INT8 only). A few hundred
        images is enough — e.g. 0.05 of a 10k val set.
    use_fp16 : bool
        Export FP16 weights with the legacy TFLite exporter.
    emit_manifest : Path | None
        Write an OTA manifest for the exported file, using the given version.

    Returns
    -------
    Path
        Path to the exported .tflite file.
    """
    if use_int8 and use_fp16:
        raise ValueError("--int8 and --fp16 are mutually exclusive")
    if use_int8 and not data:
        raise SystemExit("--int8 requires --data <data.yaml> for calibration.")
    if emit_manifest is not None and not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", version or ""):
        raise ValueError("--emit-manifest requires a URL-safe --version (e.g. v2.0.1)")
    try:
        from ultralytics import YOLO
    except ImportError:
        raise SystemExit(
            "ultralytics not installed.\n"
            "Run: pip install 'ultralytics<8.4.83'"
        )

    print(f"[1/3] Loading model: {model_name}  (downloads ~6 MB if not cached)")
    model = YOLO(model_name)

    print(f"[2/3] Exporting to TFLite  (imgsz={imgsz}, int8={use_int8}, fp16={use_fp16}) ...")
    export_kwargs = dict(format="tflite", imgsz=imgsz)
    if use_int8:
        export_kwargs["int8"] = True
        export_kwargs["data"] = data
        export_kwargs["fraction"] = fraction

    if use_fp16:
        export_kwargs["half"] = True

    result = model.export(**export_kwargs)

    # Ultralytics writes the export NEXT TO THE WEIGHTS, e.g.
    # <weights_dir>/<stem>_saved_model/<stem>_float32.tflite. For a fine-tuned run
    # (best.pt in runs/detect/.../weights/) that is not the CWD, so resolve relative
    # to the model file's directory, then fall back to a recursive search.
    model_dir = Path(model_name).resolve().parent
    stem = Path(model_name).stem
    suffix = "int8" if use_int8 else "float16" if use_fp16 else "float32"
    tflite_path = model_dir / f"{stem}_saved_model" / f"{stem}_{suffix}.tflite"

    if isinstance(result, (str, Path)):
        reported = Path(result)
        if reported.is_file() and reported.name.endswith(f"_{suffix}.tflite"):
            tflite_path = reported
    if not tflite_path.is_file():
        raise FileNotFoundError(f"Export finished but the expected _{suffix}.tflite file was not found")

    if emit_manifest is not None and version is not None:
        names = model.names
        labels = [names[index] for index in sorted(names)] if isinstance(names, dict) else list(names)
        stride = max(int(model.model.stride.max()), 32)
        height, width = (imgsz, imgsz) if isinstance(imgsz, int) else imgsz
        input_shape = tuple((size + stride - 1) // stride * stride for size in (height, width))
        model_format = "int8" if use_int8 else "fp16" if use_fp16 else "fp32"
        write_manifest(emit_manifest, tflite_path, version, model_format, input_shape, labels)

    print(f"[3/3] Export complete: {tflite_path.resolve()}")
    return tflite_path


def copy_to_assets(tflite_path: Path) -> None:
    """Copy the exported model to the Android assets directory."""
    assets_dir = Path(
        "android_app/app/src/main/assets"
    )
    assets_dir.mkdir(parents=True, exist_ok=True)

    dest = assets_dir / "yolov8n.tflite"
    shutil.copy2(tflite_path, dest)
    print(f"\n✅  Model copied to: {dest.resolve()}")
    print("   The app uses adas_v2_int8.tflite. To use this model instead, change")
    print("   BUNDLED_MODEL_FILENAME in InferenceEngine.kt and rebuild.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Export YOLOv8n → TFLite for ADAS Android app")
    parser.add_argument("--model",  default="yolov8n.pt",
                        help="Weights to export: 'yolov8n.pt' (stock) or a fine-tuned "
                             "runs/detect/<name>/weights/best.pt (Phase 3)")
    precision = parser.add_mutually_exclusive_group()
    precision.add_argument("--int8", action="store_true", help="Export INT8 quantized model (faster, smaller)")
    precision.add_argument("--fp16", action="store_true", help="Export an FP16 TFLite model")
    parser.add_argument("--data",   default=None,
                        help="Dataset YAML for INT8 calibration (required with --int8), "
                             "e.g. ~/adas-data/idd_yolo/data.yaml")
    parser.add_argument("--fraction", type=float, default=1.0,
                        help="Fraction of the calibration set to use for INT8 (default: 1.0)")
    parser.add_argument("--imgsz", type=parse_imgsz, default=320, help="Square side or WIDTHxHEIGHT (default: 320)")
    parser.add_argument("--emit-manifest", type=Path, help="Write an OTA manifest to this JSON path")
    parser.add_argument("--version", help="Model version placed in the OTA manifest")
    parser.add_argument("--no-copy", action="store_true", help="Skip auto-copy to assets/ folder")
    args = parser.parse_args()
    if args.emit_manifest and not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", args.version or ""):
        parser.error("--emit-manifest requires a URL-safe --version (e.g. v2.0.1)")

    tflite_file = export_yolov8_tflite(model_name=args.model, imgsz=args.imgsz,
                                       use_int8=args.int8, data=args.data,
                                       fraction=args.fraction, use_fp16=args.fp16,
                                       emit_manifest=args.emit_manifest, version=args.version)

    if not args.no_copy:
        copy_to_assets(tflite_file)
    else:
        print(f"\nModel exported to: {tflite_file.resolve()}")
        print("Copy it manually to:  android_app/app/src/main/assets/yolov8n.tflite")


if __name__ == "__main__":
    main()
