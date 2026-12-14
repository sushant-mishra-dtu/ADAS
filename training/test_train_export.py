import contextlib
import hashlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

import export_model
from training import train_v2


class ExportTest(unittest.TestCase):
    def test_parse_square_and_rectangular_sizes(self):
        self.assertEqual(export_model.parse_imgsz("320"), 320)
        self.assertEqual(export_model.parse_imgsz("480x288"), (288, 480))
        for value in ("0", "480x0", "abc", "2x3x4"):
            with self.subTest(value=value), self.assertRaises(export_model.argparse.ArgumentTypeError):
                export_model.parse_imgsz(value)

    def test_fp16_exports_and_emits_ota_manifest(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            model_dir = root / "best_saved_model"
            model_dir.mkdir()
            (model_dir / "best_float32.tflite").write_bytes(b"wrong precision")
            fp16 = model_dir / "best_float16.tflite"
            fp16.write_bytes(b"actual model bytes")
            model = Mock(names={1: "car", 0: "person"})
            model.model.stride.max.return_value = 32
            model.export.return_value = str(fp16)
            manifest = root / "manifest.json"
            with patch.dict(sys.modules, {"ultralytics": SimpleNamespace(YOLO=Mock(return_value=model))}):
                exported = export_model.export_yolov8_tflite(
                    str(root / "best.pt"), imgsz=(287, 479), use_fp16=True,
                    emit_manifest=manifest, version="v2.0.1",
                )
            self.assertEqual(exported, fp16)
            model.export.assert_called_once_with(format="tflite", imgsz=(287, 479), half=True)
            self.assertEqual(json.loads(manifest.read_text()), {
                "version": "v2.0.1",
                "format": "fp16",
                "downloadUrl": "/models/files/v2.0.1/model.tflite",
                "sha256": hashlib.sha256(fp16.read_bytes()).hexdigest(),
                "inputWidth": 480,
                "inputHeight": 288,
                "labels": ["person", "car"],
                "thresholds": {},
            })

    def test_precision_switches_are_exclusive_and_manifest_needs_version(self):
        for options in (["--int8", "--fp16"], ["--emit-manifest", "model.json"]):
            with self.subTest(options=options), patch.object(sys, "argv", ["export_model.py", *options]), \
                    contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as error:
                export_model.main()
            self.assertEqual(error.exception.code, 2)
        with self.assertRaises(ValueError):
            export_model.export_yolov8_tflite(use_int8=True, use_fp16=True)


class TrainingTest(unittest.TestCase):
    def test_yolo_augmentations_reach_trainer_and_provenance(self):
        with tempfile.TemporaryDirectory() as directory:
            yaml = Path(directory) / "partner.yaml"
            yaml.write_text("train: train/images\nval: valid/images\n", encoding="utf-8")
            model = Mock()
            model.trainer.save_dir = Path(directory) / "actual-run"
            argv = ["train_v2.py", "--data", str(yaml), "--data-license", "partner", "--accept-agpl",
                    "--copy-paste", "0.3", "--mosaic", "0.6", "--mixup", "0.2", "--class-balance"]
            with patch.object(sys, "argv", argv), patch.dict(
                sys.modules, {"ultralytics": SimpleNamespace(YOLO=Mock(return_value=model))}
            ):
                train_v2.main()
            model.train.assert_called_once_with(
                data=str(yaml), imgsz=320, epochs=100, batch=16, patience=100, device="0", name="v2_yolov8",
                copy_paste=0.3, mosaic=0.6, mixup=0.2, cls_pw=1.0,
            )
            provenance = json.loads((model.trainer.save_dir / "provenance.json").read_text())
            self.assertEqual(provenance["augmentations"], {
                "copy_paste": 0.3, "mosaic": 0.6, "mixup": 0.2, "class_balance": 1.0,
            })
            self.assertTrue(provenance["agpl_accepted"])

    def test_all_firewall_gates_reject_disallowed_inputs(self):
        with tempfile.TemporaryDirectory() as directory:
            yaml = Path(directory) / "partner.yaml"
            yaml.write_text("train: /data/india-driving/train\n", encoding="utf-8")
            with contextlib.redirect_stderr(io.StringIO()):
                for gate, args in (
                    (train_v2.check_weights, (os.path.join("idd", "yolov8n.pt"),)),
                    (train_v2.check_weights, ("best.pt",)),
                    (train_v2.check_dataset, (str(yaml), "partner")),
                    (train_v2.check_framework_license, ("yolov8", False)),
                ):
                    with self.subTest(gate=gate.__name__), self.assertRaises(SystemExit) as error:
                        gate(*args)
                    self.assertEqual(error.exception.code, 2)

    def test_teacher_is_verified_and_only_recorded_for_apache_nano(self):
        with tempfile.TemporaryDirectory() as directory:
            model = Path(directory) / "rf-detr-large.pth"
            model.write_bytes(b"mock official checkpoint")
            args = SimpleNamespace(teacher_checkpoint=str(model), arch="rfdetr", weights="rf-detr-nano.pth",
                                   data=str(Path(directory) / "partner.yaml"), data_license="partner",
                                   imgsz=320, epochs=1)
            with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                train_v2.check_teacher(args)
            digest = hashlib.md5(model.read_bytes(), usedforsecurity=False).hexdigest()
            with patch.object(train_v2, "RFDETR_TEACHER_MD5", digest):
                args.distillation = train_v2.check_teacher(args)
                train_v2.write_provenance(args, directory)
                args.arch = "yolov8"
                with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                    train_v2.check_teacher(args)
            metadata = json.loads((Path(directory) / "provenance.json").read_text())["distillation"]
            self.assertEqual(metadata["teacher_checkpoint_sha256"], hashlib.sha256(model.read_bytes()).hexdigest())
            self.assertEqual(metadata["teacher_license"], "Apache-2.0")
            self.assertEqual(metadata["student_arch"], "RF-DETR Nano")
            self.assertEqual(metadata["jev_role"], "curator-only")
            self.assertEqual(metadata["status"], "planned")


if __name__ == "__main__":
    unittest.main()
