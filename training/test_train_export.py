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

    def run_libreyolo(self, root, *extra, train=None, download=None):
        data = root / "partner.yaml"
        if not data.exists():
            data.write_text("train: train/images\nval: valid/images\n", encoding="utf-8")
        model = Mock()
        model.return_value.train.side_effect = train
        modules = {"libreyolo": SimpleNamespace(LibreYOLO=model),
                   "libreyolo.utils.download": SimpleNamespace(download_url_to_path=download)}
        stock = train_v2.ARCHITECTURES["libreyolo"]["stock_weights"]
        digest = hashlib.sha256(b"stock").hexdigest()
        argv = ["train_v2.py", "--arch", "libreyolo", "--data", str(data), "--data-license", "partner",
                "--output-dir", str(root / "run"), *extra]
        with patch.object(sys, "argv", argv), patch.dict(sys.modules, modules), \
                patch.dict(stock, {name: (license, digest) for name, (license, _) in stock.items()}), \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            train_v2.main()
        return model

    def test_libreyolo_trains_like_the_app_sees_and_records_the_licence(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            weights = root / "LibreYOLO9t.pt"
            weights.write_bytes(b"stock")
            model = self.run_libreyolo(root, "--weights", str(weights), "--epochs", "30", "--batch", "4",
                                       "--device", "cpu", "--patience", "5", "--mosaic", "0.6", "--mixup", "0")
            model.assert_called_once_with(str(weights), device="cpu")
            model.return_value.train.assert_called_once_with(
                data=str(root / "partner.yaml"), imgsz=320, epochs=30, batch=4, patience=5, device="cpu",
                project=str(root), name="run", exist_ok=True, resume=False, letterbox_pad="center",
                mosaic_prob=0.6, mixup_prob=0.0,
            )
            record = json.loads((root / "run" / "provenance.json").read_text())
            self.assertEqual(record["framework_license"], "MIT")
            self.assertEqual(record["base_weights_license"], "MIT")
            self.assertEqual(record["base_weights_sha256"], hashlib.sha256(b"stock").hexdigest())
            self.assertTrue(record["commercially_clean"])

    def test_libreyolo_download_interrupt_and_resume(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.chdir(directory):
            root = Path(directory)
            run = root / "run"
            last = run / "weights" / "last.pt"
            manifest = run / "provenance.json"

            def download(url, path):
                self.assertEqual(url, "https://huggingface.co/LibreYOLO/LibreYOLO9t/resolve/main/LibreYOLO9t.pt")
                path.parent.mkdir(parents=True)
                path.write_bytes(b"stock")

            def interrupted(**options):
                self.assertFalse(options["resume"])
                last.parent.mkdir()
                last.write_bytes(b"epoch 1")
                raise KeyboardInterrupt

            with self.assertRaises(KeyboardInterrupt):
                self.run_libreyolo(root, "--resume", train=interrupted, download=download)
            record = json.loads(manifest.read_text())
            self.assertEqual(record["status"], "training")
            with self.assertRaises(SystemExit):
                self.run_libreyolo(root)
            self.run_libreyolo(root, "--resume", "--check-only")
            self.assertEqual(json.loads(manifest.read_text()), record)
            manifest.unlink()
            with self.assertRaises(SystemExit):
                self.run_libreyolo(root, "--resume")
            manifest.write_text(json.dumps({**record, "base_weights_sha256": "unknown"}))
            with self.assertRaises(SystemExit):
                self.run_libreyolo(root, "--resume")
            manifest.write_text(json.dumps(record))
            with patch.object(train_v2, "_trained_epochs", return_value=12):
                self.run_libreyolo(root, "--resume", "--epochs", "12").return_value.train.assert_not_called()
            with patch.object(train_v2, "_trained_epochs", return_value=1):
                model = self.run_libreyolo(root, "--resume", "--epochs", "12")
            model.assert_called_once_with(str(last), device="cpu")
            options = model.return_value.train.call_args.kwargs
            self.assertTrue(options["resume"])
            self.assertEqual(options["epochs"], 12)
            self.assertEqual(json.loads(manifest.read_text())["status"], "complete")
            last.rename(last.with_name("best.pt"))
            with self.assertRaises(SystemExit):
                self.run_libreyolo(root, "--resume")

    def test_libreyolo_rejects_unverified_weights_and_disallowed_inputs(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            weights = root / "LibreYOLO9t.pt"

            def corrupt(url, path):
                path.parent.mkdir(parents=True)
                path.write_bytes(b"tampered")

            with self.assertRaises(SystemExit):
                self.run_libreyolo(root, "--weights", str(weights), download=corrupt)
            weights.write_bytes(b"tampered")
            with self.assertRaises(SystemExit):
                self.run_libreyolo(root, "--weights", str(weights), "--check-only")
            weights.write_bytes(b"stock")
            (root / "idd.yaml").write_text("train: train/images\n")
            for flags in (("--weights", str(root / "idd" / weights.name)), ("--data", str(root / "idd.yaml")),
                          ("--data-license", "idd"), ("--copy-paste", "0.5"), ("--class-balance", "0.3"),
                          ("--imgsz", "640")):
                with self.subTest(flags=flags), self.assertRaises(SystemExit):
                    self.run_libreyolo(root, "--weights", str(weights), "--check-only", *flags)
            (root / "partner.yaml").write_text("train: /data/india-driving/train\n")
            with self.assertRaises(SystemExit):
                self.run_libreyolo(root, "--weights", str(weights), "--check-only")
            (root / "partner.yaml").write_text("train: train\nannotations: {train: train/_annotations.coco.json}\n")
            (root / "train").mkdir()
            (root / "train" / "_annotations.coco.json").write_text('{"images": [{"file_name": "IDD_0001.jpg"}]}')
            with self.assertRaises(SystemExit):
                self.run_libreyolo(root, "--weights", str(weights), "--check-only")
            self.assertFalse((root / "run" / "provenance.json").exists())

    def run_rfdetr(self, root, *extra, train=None):
        """Run the real CLI against a mocked RF-DETR and return the mocked model class."""
        data = Path(root) / "coco"
        (data / "train").mkdir(parents=True, exist_ok=True)
        (data / "train" / "_annotations.coco.json").write_text('{"images": []}', encoding="utf-8")
        nano = Mock()
        nano.return_value.train.side_effect = train
        argv = ["train_v2.py", "--arch", "rfdetr", "--data", str(data), "--data-license", "partner",
                "--output-dir", str(Path(root) / "run"), *extra]
        with patch.object(sys, "argv", argv), contextlib.redirect_stdout(io.StringIO()), \
                contextlib.redirect_stderr(io.StringIO()), \
                patch.dict(sys.modules, {"rfdetr": SimpleNamespace(RFDETRNano=nano)}):
            train_v2.main()
        return nano

    def test_rfdetr_trains_at_the_recorded_size_in_the_output_dir(self):
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory) / "run"
            nano = self.run_rfdetr(directory, "--resume")  # nothing to resume yet: starts fresh
            nano.assert_called_once_with(pretrain_weights="rf-detr-nano.pth", resolution=320)
            options = nano.return_value.train.call_args.kwargs
            self.assertEqual(options["output_dir"], str(run))
            self.assertIsNone(options["resume"])
            provenance = json.loads((run / "provenance.json").read_text())
            self.assertEqual((provenance["status"], provenance["imgsz"]), ("complete", 320))

    def test_rfdetr_interrupted_run_resumes_but_is_never_overwritten(self):
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory) / "run"
            last = run / "last.ckpt"

            def interrupted(**_):
                last.write_bytes(b"epoch 1")
                raise KeyboardInterrupt

            with self.assertRaises(KeyboardInterrupt):
                self.run_rfdetr(directory, train=interrupted)
            self.assertEqual(json.loads((run / "provenance.json").read_text())["status"], "training")

            with self.assertRaises(SystemExit) as error:
                self.run_rfdetr(directory)
            self.assertEqual(error.exception.code, 2)
            options = self.run_rfdetr(directory, "--resume").return_value.train.call_args.kwargs
            self.assertEqual(options["resume"], str(last))

    def test_resume_rejects_checkpoints_of_unknown_or_different_lineage(self):
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory) / "run"
            run.mkdir()
            (run / "last.ckpt").write_bytes(b"came from somewhere else")
            good = {"status": "training", "arch": "rfdetr", "base_weights": "rf-detr-nano.pth",
                    "data_license_ack": "partner", "imgsz": 320}
            for record in (None, "not json", {**good, "status": "checked"}, {**good, "base_weights": "best.pt"},
                           {**good, "data_license_ack": "commercial"}, {**good, "imgsz": 384}):
                if record is not None:
                    text = record if isinstance(record, str) else json.dumps(record)
                    (run / "provenance.json").write_text(text, encoding="utf-8")
                with self.subTest(record=record), self.assertRaises(SystemExit) as error:
                    self.run_rfdetr(directory, "--resume")
                self.assertEqual(error.exception.code, 2)
            (run / "provenance.json").write_text(json.dumps(good), encoding="utf-8")
            self.run_rfdetr(directory, "--resume", "--check-only")
            self.assertEqual(json.loads((run / "provenance.json").read_text()), good)
            self.run_rfdetr(directory, "--resume")


if __name__ == "__main__":
    unittest.main()
