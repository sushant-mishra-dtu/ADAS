#!/usr/bin/env python3
"""
train_v2.py — Train a COMMERCIAL-TRACK (v2) detector with the license firewall
enforced in code, not just in docs.

The go-to-market is "license the pipeline, not the model": a partner supplies
their own (commercially usable) road data and this pipeline trains a v2 model
they own outright. This script enforces three rules:

  RULE 1 — v2 must start from STOCK weights (e.g. yolov8n.pt), NEVER from the
           IDD-trained best.pt. Fine-tuning off the IDD checkpoint makes the
           result an IDD derivative and drags the non-commercial license back in.
  RULE 2 — the dataset must not be IDD. This script checks the data.yaml path
           and contents for IDD markers and requires an explicit provenance
           acknowledgement (--data-license) from the operator.

  RULE 3 — the DETECTOR FRAMEWORK must be commercially usable. Ultralytics
           YOLOv8 is AGPL-3.0: shipping it commercially requires an Ultralytics
           Enterprise License. This used to be an unenforced printed reminder;
           it is now a gate. Choosing --arch yolov8 requires passing
           --accept-agpl to state on the record that the licence is procured.

The clean paths are --arch libreyolo (YOLOv9-t, MIT) and --arch rfdetr (Apache-2.0).
Code and weights are permissive, so a v2 trained either way clears BOTH halves of the
firewall at once: no IDD lineage and no AGPL obligation. Use libreyolo for the model
that runs on the phone; RF-DETR Nano is too slow there (see README.md).

Usage:
    # Recommended for the phone: YOLOv9-t through LibreYOLO (MIT).
    python train_v2.py --arch libreyolo --data /path/to/data.yaml --data-license partner \
        --output-dir runs/road --resume

    # Permissive and commercially clean, but too slow for live use on the phone.
    python train_v2.py --arch rfdetr --weights rf-detr-nano.pth \
        --data /path/to/partner_data.yaml --data-license partner --epochs 100

    # Legacy path: requires an Ultralytics Enterprise Licence.
    python train_v2.py --arch yolov8 --accept-agpl \
        --data /path/to/partner_data.yaml --data-license commercial

    # Interruptible machines (Google Colab): keep checkpoints on storage that
    # survives the session, and re-run the same command to continue.
    python train_v2.py --arch rfdetr --data /path/to/coco_dir --data-license partner \
        --output-dir /content/drive/MyDrive/adas_v2/run1 --resume

    training/train_v2_colab.ipynb wraps this for Colab.

Same knobs as train.py otherwise (imgsz MUST stay 320 to match the app).

Training augmentations (YOLOv8): pass --copy-paste, --mosaic and --mixup with
values in [0, 1]. Copy-paste requires polygon labels. --class-balance optionally
takes a power in [0, 1] (default when supplied: 1) and uses Ultralytics cls_pw.
For RF-DETR, prepare an augmented/balanced COCO training split upstream. The
RF-DETR trainer used here has no equivalent multi-image augmentation hooks.

RF-DETR Large -> Nano distillation plan (Apache-2.0):
    Obtain the published rf-detr-large.pth from Roboflow and pass its local path
    as --teacher-checkpoint with --arch rfdetr and stock rf-detr-nano.pth.
    The trainer records the verified teacher and student lineage in provenance.
    For offline distillation, run Large on approved partner training frames,
    map detections to the partner taxonomy, review the resulting pseudo-labels,
    and add them to a COCO training split for Nano. Keep validation/test splits
    human-labeled and hold them out of pseudo-label generation. This script
    trains Nano on the supplied split. Teacher inference and distillation loss
    are outside this trainer.
    Jev may select or prioritize frames for annotation. Jev outputs may never
    be used as training targets, pseudo-labels, or a distillation teacher.
"""
import argparse
import hashlib
import json
import os
import sys
from datetime import datetime, timezone
from pathlib import Path

# Filename fragments that indicate an IDD-derived checkpoint or dataset.
IDD_MARKERS = ("idd", "india_driving", "india-driving", "insaan")
RFDETR_TEACHER = "rf-detr-large.pth"
# Published in Roboflow's rfdetr.assets.model_weights.ModelWeights registry.
RFDETR_TEACHER_MD5 = "992c8e862aa733a7bb2777e45d49f1a0"
RFDETR_NANO_MD5 = "fb6504cce7fbdc783f7a46991f07639f"
AUGMENTATION_OPTIONS = ("copy_paste", "mosaic", "mixup", "class_balance")
# RF-DETR rewrites this full checkpoint (weights, optimizer, schedule) every epoch.
RFDETR_LAST_CHECKPOINT = "last.ckpt"
LIBREYOLO_LAST_CHECKPOINT = "weights/last.pt"

# Supported detector architectures and their licensing posture.
#
# "permissive" architectures need no extra paperwork to ship commercially;
# "copyleft" ones do, and are gated behind --accept-agpl.
ARCHITECTURES = {
    "libreyolo": {
        "framework": "LibreYOLO",
        "license": "MIT",
        "permissive": True,
        # License and SHA-256 from the Hugging Face LibreYOLO/LibreYOLO9t repo. Only add a
        # model that export_libreyolo.py can convert; see "Lighter models" in README.md.
        "stock_weights": {
            "LibreYOLO9t.pt": ("MIT", "b4d7e93f9e0393830fb42e6135c0e3464b2673b05e5ecf4b7f2374ec18e39eb2"),
        },
        "default_weights": "LibreYOLO9t.pt",
    },
    "yolov8": {
        "framework": "Ultralytics YOLOv8",
        "license": "AGPL-3.0",
        "permissive": False,
        "stock_weights": {
            "yolov8n.pt", "yolov8s.pt", "yolov8m.pt", "yolov8l.pt", "yolov8x.pt",
        },
        "default_weights": "yolov8n.pt",
    },
    "rfdetr": {
        "framework": "RF-DETR",
        "license": "Apache-2.0",
        "permissive": True,
        "stock_weights": {
            "rf-detr-nano.pth", "rf-detr-small.pth", "rf-detr-base.pth",
            "rf-detr-medium.pth", "rf-detr-large.pth",
        },
        "default_weights": "rf-detr-nano.pth",
    },
}

# Back-compat alias: the original name, now the yolov8 entry's stock set.
STOCK_WEIGHTS = ARCHITECTURES["yolov8"]["stock_weights"]


def die(msg: str) -> None:
    print(f"\n*** FIREWALL VIOLATION — refusing to train ***\n{msg}\n", file=sys.stderr)
    sys.exit(2)


def check_weights(weights: str, arch: str = "yolov8") -> None:
    """RULE 1: start from stock weights only, for the chosen architecture."""
    base = os.path.basename(weights)
    if arch != "libreyolo":
        base = base.lower()
    if any(m in weights.lower() or m in os.path.realpath(weights).lower() for m in IDD_MARKERS):
        die(f"Weights '{weights}' look IDD-derived. v2 must start from stock "
            f"weights (e.g. {ARCHITECTURES[arch]['default_weights']}), never the "
            f"IDD best.pt.")
    known = ARCHITECTURES[arch]["stock_weights"]
    if base not in known:
        die(f"'{base}' is not a recognized stock {arch} checkpoint. "
            f"Start from {ARCHITECTURES[arch]['default_weights']} or another stock variant.")
    if arch == "libreyolo" and os.path.exists(weights) and _sha256(weights) != known[base][1]:
        die(f"SHA-256 mismatch for '{weights}': expected stock LibreYOLO weights.")


def check_framework_license(arch: str, accept_agpl: bool) -> dict:
    """RULE 3: the detector framework itself must be commercially usable.

    Returns the architecture spec so callers can record it in provenance.
    """
    spec = ARCHITECTURES.get(arch)
    if spec is None:
        die(f"Unknown --arch '{arch}'. Choose from: {', '.join(sorted(ARCHITECTURES))}.")
    if not spec["permissive"] and not accept_agpl:
        die(f"{spec['framework']} is {spec['license']}. Shipping a v2 model trained "
            f"with it commercially requires an Ultralytics Enterprise License.\n"
            f"Either:\n"
            f"  - use the permissive path:  --arch libreyolo   (MIT, no "
            f"obligation, runs live on the phone), or\n"
            f"  - pass --accept-agpl to record that the Enterprise License is "
            f"procured.")
    return spec


def check_dataset(data_yaml: str, license_ack: str) -> None:
    """RULE 2: dataset must be non-IDD and its provenance acknowledged."""
    path = Path(data_yaml)
    if any(m in data_yaml.lower() or m in str(path.resolve()).lower() for m in IDD_MARKERS):
        die(f"Dataset path '{data_yaml}' looks like IDD. v2 requires commercially "
            f"usable data (partner-supplied, self-collected, or commercially licensed).")
    try:
        root = path if path.is_dir() else path.parent
        configs = [root / split / "_annotations.coco.json" for split in ("train", "valid", "test")]
        configs = [config for config in configs if config.is_file()]
        if not path.is_dir():
            configs.insert(0, path)
        elif not configs:
            die(f"Dataset directory '{data_yaml}' has no COCO annotation indexes.")
        for config in configs:
            if any(m in config.read_text(encoding="utf-8").lower() for m in IDD_MARKERS):
                die(f"'{config}' references IDD paths/names internally.")
    except FileNotFoundError:
        die(f"Dataset config not found: {data_yaml}")
    if license_ack not in ("commercial", "self-collected", "partner"):
        die("You must acknowledge data provenance with --data-license "
            "{commercial|self-collected|partner}. IDD is not an option for v2.")


def check_teacher(args: argparse.Namespace) -> dict | None:
    """Verify the optional official Large teacher and record its intended role."""
    if not args.teacher_checkpoint:
        return None
    if args.arch != "rfdetr" or os.path.basename(args.weights).lower() != "rf-detr-nano.pth":
        die("--teacher-checkpoint requires --arch rfdetr with stock RF-DETR Nano student weights.")
    path = Path(args.teacher_checkpoint)
    check_weights(str(path), "rfdetr")
    if path.name.lower() != RFDETR_TEACHER or not path.is_file():
        die("--teacher-checkpoint must point to the published local rf-detr-large.pth.")
    if _file_hash(path, hashlib.md5(usedforsecurity=False)) != RFDETR_TEACHER_MD5:
        die("Teacher checkpoint does not match Roboflow's published RF-DETR Large weights.")
    if os.path.isfile(args.weights):
        if _file_hash(args.weights, hashlib.md5(usedforsecurity=False)) != RFDETR_NANO_MD5:
            die("Student checkpoint does not match Roboflow's published RF-DETR Nano weights.")
    return {
        "method": "offline-pseudo-labeling",
        "status": "planned",
        "teacher_arch": "RF-DETR Large",
        "teacher_checkpoint": str(path.resolve()),
        "teacher_checkpoint_sha256": _sha256(path),
        "teacher_license": "Apache-2.0",
        "student_arch": "RF-DETR Nano",
        "jev_role": "curator-only",
    }


def check_resume(args: argparse.Namespace, out_dir: str) -> str | None:
    """Return the checkpoint to continue from, or None to start from stock weights.

    A resumed run inherits the checkpoint's lineage, so RULE 1 has to cover it too:
    only a checkpoint whose own provenance.json matches this run is accepted.
    """
    run = Path(out_dir)
    last = run / (LIBREYOLO_LAST_CHECKPOINT if args.arch == "libreyolo" else RFDETR_LAST_CHECKPOINT)
    if not last.is_file():
        if args.arch == "libreyolo" and ((run / RFDETR_LAST_CHECKPOINT).exists() or any(last.parent.glob("*.pt"))):
            die(f"Found existing checkpoints but no '{last}'. Choose a new run directory.")
        if args.resume:
            print(f"--resume: no {last} yet, starting from {args.weights}.")
        return None
    if not args.resume:
        print(f"'{last}' already exists and would be overwritten.\n"
              f"Pass --resume to continue it, or choose another --name or --output-dir.", file=sys.stderr)
        sys.exit(2)
    try:
        recorded = json.loads((run / "provenance.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        die(f"Cannot resume '{last}': it has no readable provenance.json, so its lineage is unknown.")
    if not isinstance(recorded, dict) or recorded.get("status") not in ("training", "complete"):
        die(f"Cannot resume '{last}': its provenance.json was not written by a training run.")
    current = {"arch": args.arch, "base_weights": args.weights,
               "data_license_ack": args.data_license, "imgsz": args.imgsz}
    if args.arch == "libreyolo":
        current.update(data_yaml=os.path.abspath(args.data), base_weights_sha256=args.stock_sha256,
                       base_weights_license=args.stock_license, augmentations=augmentation_settings(args))
    changed = [f"{key}: {recorded.get(key)!r} -> {value!r}"
               for key, value in current.items() if recorded.get(key) != value]
    if changed:
        die(f"Cannot resume '{last}' with different settings ({'; '.join(changed)}).")
    return str(last)


def augmentation_value(value: str) -> float:
    number = float(value)
    if not 0 <= number <= 1:
        raise argparse.ArgumentTypeError("expected a value between 0 and 1")
    return number


def augmentation_settings(args: argparse.Namespace) -> dict:
    return {name: getattr(args, name, None) for name in AUGMENTATION_OPTIONS}


def write_provenance(args, out_dir: str, status: str = "complete") -> None:
    """Record an auditable provenance manifest next to the run.

    status is "checked" (--check-only), "training" or "complete".
    """
    os.makedirs(out_dir, exist_ok=True)
    spec = ARCHITECTURES[args.arch]
    permissive = spec["permissive"]
    manifest = {
        "track": "v2-commercial",
        "status": status,
        "trained_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "arch": args.arch,
        "framework": spec["framework"],
        "framework_license": spec["license"],
        "base_weights": args.weights,
        "base_weights_sha256": (args.stock_sha256 if args.arch == "libreyolo" and status != "checked"
                                else _sha256(args.weights)),
        "data_yaml": os.path.abspath(args.data),
        "data_license_ack": args.data_license,
        "imgsz": args.imgsz,
        "epochs": args.epochs,
        "augmentations": augmentation_settings(args),
        "distillation": getattr(args, "distillation", None),
        # The whole point of the firewall, reduced to one auditable boolean:
        # no IDD lineage (enforced above) AND no copyleft framework obligation.
        "commercially_clean": bool(permissive),
        "agpl_accepted": bool(getattr(args, "accept_agpl", False)),
        "notes": (
            f"Trained via train_v2.py firewall-enforced pipeline on "
            f"{spec['framework']} ({spec['license']}). "
            + ("No framework licence obligation; clean for commercial use."
               if permissive else
               "AGPL-3.0 framework: commercial deployment requires an Ultralytics "
               "Enterprise License, acknowledged via --accept-agpl.")
        ),
    }
    if args.arch == "libreyolo":
        manifest["base_weights_license"] = args.stock_license
    path = os.path.join(out_dir, "provenance.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2)
    print(f"Provenance manifest: {path}")


def _file_hash(path: str | Path, digest) -> str | None:
    try:
        with open(path, "rb") as f:
            for chunk in iter(lambda: f.read(1 << 20), b""):
                digest.update(chunk)
        return digest.hexdigest()
    except OSError:
        return None  # e.g. weights not downloaded yet — Ultralytics will fetch


def _sha256(path: str | Path) -> str | None:
    return _file_hash(path, hashlib.sha256())


def train_yolov8(args) -> str:
    """Legacy path. Requires an Ultralytics Enterprise License to ship."""
    from ultralytics import YOLO

    model = YOLO(args.weights)
    augmentations = {
        "cls_pw" if name == "class_balance" else name: value
        for name, value in augmentation_settings(args).items() if value is not None
    }
    model.train(
        data=args.data,
        imgsz=args.imgsz,
        epochs=args.epochs,
        batch=args.batch,
        patience=args.patience,
        device=args.device,
        name=args.name,
        **augmentations,
    )
    return str(model.trainer.save_dir)


def _trained_epochs(checkpoint: Path) -> int:
    import torch
    return torch.load(checkpoint, map_location="cpu", weights_only=True)["epoch"] + 1


def train_libreyolo(args, out_dir: str, resume: str | None = None) -> None:
    """Permissive path for the phone: YOLOv9-t through LibreYOLO (MIT code and weights)."""
    try:
        from libreyolo import LibreYOLO
    except ImportError:
        die("LibreYOLO is not installed. Run pip install libreyolo==1.8.0")

    run = Path(out_dir).absolute()
    weights = Path(resume or args.weights).absolute()
    if not resume and not weights.exists():
        from libreyolo.utils.download import download_url_to_path

        weights = run / "stock" / weights.name
        url = f"https://huggingface.co/LibreYOLO/{weights.stem}/resolve/main/{weights.name}"
        download_url_to_path(url, weights)
    if not weights.is_file():
        die(f"Missing weights '{weights}'.")
    if not resume:
        check_weights(str(weights), args.arch)
    elif _trained_epochs(weights) >= args.epochs:
        # LibreYOLO raises here; re-running a finished command should be harmless.
        print(f"'{weights}' has already trained {args.epochs} epochs. Nothing to do.")
        return

    # A bare filename lets LibreYOLO prefer a different file under weights/.
    model = LibreYOLO(str(weights), device="cpu")
    augmentations = {f"{key}_prob": getattr(args, key) for key in ("mosaic", "mixup")
                     if getattr(args, key) is not None}
    write_provenance(args, out_dir, "training")
    model.train(
        data=args.data, imgsz=args.imgsz, epochs=args.epochs, batch=args.batch,
        patience=args.patience, device=args.device, project=str(run.parent),
        name=run.name, exist_ok=True, resume=bool(resume),
        letterbox_pad="center",  # as computeLetterbox() in the app; LibreYOLO defaults to top-left
        **augmentations,
    )


def train_rfdetr(args, out_dir: str, resume: str | None = None) -> None:
    """Permissive path: RF-DETR (Apache-2.0).

    Kept deliberately thin — RF-DETR's trainer takes a COCO-format dataset
    directory rather than Ultralytics' data.yaml, so `--data` here should point at
    the dataset root containing train/valid/test with `_annotations.coco.json`.
    The firewall gates above are format-agnostic and run either way.
    """
    try:
        from rfdetr import RFDETRNano
    except ImportError:
        die("RF-DETR is not installed in this environment.\n"
            "  pip install \"rfdetr[train]\"\n"
            "(Or run with --check-only to exercise the firewall gates alone.)")

    dataset_dir = args.data
    if os.path.isfile(dataset_dir):
        # A data.yaml was passed; RF-DETR wants the directory that holds the
        # COCO-format splits.
        dataset_dir = os.path.dirname(os.path.abspath(dataset_dir))

    model = RFDETRNano(pretrain_weights=args.weights, resolution=args.imgsz)
    # Written before training so an interrupted run can prove its lineage on --resume.
    write_provenance(args, out_dir, "training")
    model.train(
        dataset_dir=dataset_dir,
        epochs=args.epochs,
        batch_size=args.batch,
        grad_accum_steps=1,
        lr=1e-4,
        output_dir=out_dir,
        resume=resume,
        num_workers=min(os.cpu_count() or 2, 16),  # RF-DETR's default of 2 starves a fast GPU
        progress_bar="tqdm",
    )


def main() -> None:
    ap = argparse.ArgumentParser(description="Train the v2 (commercial-track) detector")
    ap.add_argument("--data", required=True,
                    help="Commercially usable data.yaml or RF-DETR COCO dataset directory (non-IDD)")
    ap.add_argument("--data-license", required=True,
                    choices=["commercial", "self-collected", "partner"],
                    help="Provenance acknowledgement for the training data")
    ap.add_argument("--arch", default="yolov8", choices=sorted(ARCHITECTURES),
                    help="Detector architecture. 'libreyolo' (YOLOv9-t, MIT) is the "
                         "commercially clean choice for the phone; 'rfdetr' is Apache-2.0; "
                         "'yolov8' is AGPL-3.0 and requires --accept-agpl.")
    ap.add_argument("--accept-agpl", action="store_true",
                    help="Record that an Ultralytics Enterprise License is procured. "
                         "Required for --arch yolov8; meaningless for permissive archs.")
    ap.add_argument("--weights", default=None,
                    help="STOCK base weights (never IDD best.pt). Defaults to the "
                         "nano checkpoint for the chosen --arch.")
    ap.add_argument("--imgsz", type=int, default=320,
                    help="MUST match INPUT_SIZE in InferenceEngine.kt (320)")
    ap.add_argument("--epochs", type=int, default=100)
    ap.add_argument("--batch", type=int, default=16)
    ap.add_argument("--patience", type=int, default=100)
    ap.add_argument("--device", default="0", help="'0' = first GPU (ROCm), or 'cpu'")
    ap.add_argument("--name", default=None,
                    help="Run name; defaults to v2_<arch>")
    ap.add_argument("--output-dir", default=None,
                    help="RF-DETR or LibreYOLO run directory; defaults to runs/detect/<name>. On Colab, "
                         "point it at mounted Google Drive so checkpoints survive the session.")
    ap.add_argument("--resume", action="store_true",
                    help="Continue from RF-DETR last.ckpt or LibreYOLO weights/last.pt, or start "
                         "fresh if there is none. --epochs stays the total, not extra epochs.")
    ap.add_argument("--copy-paste", type=augmentation_value, help="YOLO copy-paste fraction (requires polygon labels)")
    ap.add_argument("--mosaic", type=augmentation_value, help="YOLO mosaic probability")
    ap.add_argument("--mixup", type=augmentation_value, help="YOLO mixup probability")
    ap.add_argument("--class-balance", type=augmentation_value, nargs="?", const=1.0,
                    help="YOLO inverse-class-frequency loss weighting power (0 to 1)")
    ap.add_argument("--teacher-checkpoint", help="Published RF-DETR Large checkpoint for Nano distillation provenance")
    ap.add_argument("--check-only", action="store_true",
                    help="Run the firewall checks + write provenance, skip training")
    args = ap.parse_args()
    if args.weights is None:
        args.weights = ARCHITECTURES[args.arch]["default_weights"]
    if args.name is None:
        args.name = f"v2_{args.arch}"
    if args.arch == "yolov8" and (args.resume or args.output_dir):
        ap.error("--resume and --output-dir require --arch rfdetr or libreyolo.")

    # ── Firewall gates ────────────────────────────────────────────────────────
    spec = check_framework_license(args.arch, args.accept_agpl)   # RULE 3
    check_weights(args.weights, args.arch)                        # RULE 1
    check_dataset(args.data, args.data_license)                   # RULE 2
    args.distillation = check_teacher(args)
    if args.arch == "libreyolo":
        args.stock_license, args.stock_sha256 = spec["stock_weights"][Path(args.weights).name]
        if not os.path.isfile(args.data):
            ap.error("LibreYOLO requires a YOLO data.yaml file.")
        if args.imgsz != 320:
            ap.error("LibreYOLO requires --imgsz 320 to match the app.")
        if args.copy_paste is not None or args.class_balance is not None:
            ap.error("LibreYOLO detection does not support --copy-paste or --class-balance. "
                     "Use --mosaic and --mixup.")
    if args.arch == "rfdetr" and any(augmentation_settings(args).values()):
        ap.error("These augmentation hooks require --arch yolov8. For RF-DETR, prepare the COCO training split upstream.")
    print(f"Firewall checks passed: {spec['framework']} ({spec['license']}), "
          f"stock base weights, non-IDD data acknowledged.")
    if spec["permissive"]:
        print("This run is commercially clean end to end: no IDD lineage, no "
              "copyleft framework obligation.\n")
    else:
        print("REMINDER: AGPL-3.0 framework — an Ultralytics Enterprise License is "
              "required for commercial deployment (recorded via --accept-agpl).\n")

    out_dir = args.output_dir or os.path.join("runs", "detect", args.name)
    resume = check_resume(args, out_dir) if args.arch != "yolov8" else None
    if args.check_only:
        if resume is None:  # never downgrade the record of a run that already has progress
            write_provenance(args, out_dir, "checked")
        print("--check-only: stopping before training.")
        return

    # Imports live inside main so --check-only works without either framework
    # installed — the firewall gates must be runnable on any machine.
    if args.arch == "rfdetr":
        train_rfdetr(args, out_dir, resume)
    elif args.arch == "libreyolo":
        train_libreyolo(args, out_dir, resume)
    else:
        out_dir = train_yolov8(args)
    write_provenance(args, out_dir)
    if args.arch == "rfdetr":
        best = os.path.join(out_dir, "checkpoint_best_total.pth")
        print(f"\nDone. v2 weights: {best}")
        print("Next: export to .tflite with RF-DETR's format=\"litert\" (last step of "
              "training/train_v2_colab.ipynb). Its onnx2tf route crashes on this model.")
        print("NOTE: RF-DETR output is a DETR-style [boxes, logits] pair, NOT "
              "YOLOv8's [1,16,2100]. InferenceEngine.parseOutput() must be "
              "rewritten for it — no NMS needed, but boxes are cxcywh in [0,1] "
              "and logits need a sigmoid, not YOLO's objectness layout.")
    elif args.arch == "libreyolo":
        print(f"\nDone. v2 weights: {os.path.join(out_dir, 'weights', 'best.pt')}")
        print("Next: training/export_libreyolo.py makes the INT8 .tflite for the app.")
    else:
        best = os.path.join(out_dir, "weights", "best.pt")
        print(f"\nDone. v2 weights: {best}")
        print(f"Next: python export_model.py --model {best} --imgsz {args.imgsz}")
        print("The 12-class head order must match idd_labels.txt only if you keep "
              "the same label file; otherwise update assets + parseOutput class count.")


if __name__ == "__main__":
    main()
