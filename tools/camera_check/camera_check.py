"""Offline camera check over folders of JPEG clips.

Same algorithm as the Kotlin ``camcheck/CameraCheck.kt`` in the app:
each frame is averaged to a 32x24 grid, then ``uniform`` / ``same``
streaks are timed. COVERED wins over FROZEN at the same instant.
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass, field
from enum import Enum
from pathlib import Path

import numpy as np
from PIL import Image

GRID_W = 32
GRID_H = 24


class CameraStatus(str, Enum):
    OK = "OK"
    COVERED = "COVERED"
    FROZEN = "FROZEN"


# Short aliases, mirroring the Kotlin names where that reads naturally.
OK = CameraStatus.OK
COVERED = CameraStatus.COVERED
FROZEN = CameraStatus.FROZEN


@dataclass(frozen=True)
class CameraCheckConfig:
    """Defaults match the Kotlin stub (CameraCheck.kt)."""

    min_speed_kmh: float = 10
    hold_ms: int = 1500
    recover_ms: int = 500
    max_gap_ms: int = 1000


@dataclass(frozen=True)
class FrameMetrics:
    mean: float
    std: float
    texture: float
    range: float  # 98th minus 2nd percentile
    uniform: bool


def frame_metrics(grid: np.ndarray) -> FrameMetrics:
    """Metrics for one grid of cell means (any 2-D shape; CLI uses 24x32)."""
    g = np.asarray(grid, dtype=np.float64)
    if g.ndim != 2 or g.size == 0:
        raise ValueError("grid must be a non-empty 2-D array")
    mean = float(g.mean())
    std = float(g.std())  # population std, as specified
    # Texture: average of horizontal and vertical neighbour differences.
    parts = []
    if g.shape[1] > 1:
        parts.append(float(np.abs(np.diff(g, axis=1)).mean()))
    if g.shape[0] > 1:
        parts.append(float(np.abs(np.diff(g, axis=0)).mean()))
    texture = float(np.mean(parts)) if parts else 0.0
    # numpy's default percentile method is linear interpolation.
    p98, p2 = np.percentile(g, [98, 2])
    pct_range = float(p98 - p2)
    if mean < 25:
        # A few small lamps on a black road fill less than 2 % of the cells,
        # so the percentiles miss them: look at the brightest cell as well.
        uniform = pct_range < 4 and float(g.max()) - mean < 5
    else:
        uniform = std < 20 and texture < 2.0
    return FrameMetrics(mean=mean, std=std, texture=texture,
                          range=pct_range, uniform=uniform)


def _is_same(current: np.ndarray, reference: np.ndarray, mean: float) -> bool:
    if mean < 25:
        return bool(np.array_equal(current, reference))
    diff = np.abs(current - reference)
    return float(diff.mean()) <= 0.25 and float(diff.max()) <= 1.5


class CameraCheck:
    """Stateful per-clip tracker; create one instance per clip."""

    def __init__(self, config: CameraCheckConfig | None = None) -> None:
        self.config = config or CameraCheckConfig()
        self._status = CameraStatus.OK
        self._reference: np.ndarray | None = None
        self._prev_t: int | None = None
        self._uniform_since: int | None = None
        self._same_since: int | None = None
        self._recover_since: int | None = None

    @property
    def status(self) -> CameraStatus:
        return self._status

    def reset(self) -> None:
        self.__init__(self.config)

    def update(self, grid, t_ms, speed_kmh=None) -> CameraStatus:
        """Feed one grid. ``speed_kmh=None`` means no real speed (timers off)."""
        g = np.asarray(grid, dtype=np.float64)
        if g.ndim != 2 or g.size == 0:
            raise ValueError("grid must be a non-empty 2-D array")
        if self._reference is not None and g.shape != self._reference.shape:
            raise ValueError("grid shape changed within a clip")
        t = int(t_ms)
        cfg = self.config

        metrics = frame_metrics(g)
        if self._reference is None:
            same = True
        else:
            same = _is_same(g, self._reference, metrics.mean)

        gap_restart = self._prev_t is not None and (
            t <= self._prev_t or t - self._prev_t > cfg.max_gap_ms)
        if gap_restart:
            self._uniform_since = None
            self._same_since = None
            self._recover_since = None

        speed_valid = speed_kmh is not None and speed_kmh >= cfg.min_speed_kmh
        if speed_valid:
            if metrics.uniform:
                if self._uniform_since is None:
                    self._uniform_since = t
            else:
                self._uniform_since = None
            if same:
                if self._same_since is None:
                    self._same_since = t
            else:
                # This frame starts a new unchanged run, so it is the
                # first frame of the next possible same streak.
                self._same_since = t
        else:
            # Timers run only with real speed at/above the minimum.
            self._uniform_since = None
            self._same_since = None

        # A frame that is not "same" becomes the new reference.
        if self._reference is None or not same:
            self._reference = g.copy()

        if self._status is CameraStatus.OK:
            covered_due = (self._uniform_since is not None
                           and t - self._uniform_since >= cfg.hold_ms)
            frozen_due = (self._same_since is not None
                          and t - self._same_since >= cfg.hold_ms)
            if covered_due:  # COVERED wins over FROZEN.
                self._status = CameraStatus.COVERED
            elif frozen_due:
                self._status = CameraStatus.FROZEN
        else:
            # Once raised, recovery depends on the picture only (speed
            # and gaps aside): frames neither uniform nor same as their
            # predecessor run, held for recoverMs.
            if not metrics.uniform and not same:
                if self._recover_since is None:
                    self._recover_since = t
                if t - self._recover_since >= cfg.recover_ms:
                    self._status = CameraStatus.OK
                    self._recover_since = None
            else:
                self._recover_since = None

            # COVERED may not turn into FROZEN; the reverse may become
            # COVERED when the picture stays uniform long enough.
            if self._status is CameraStatus.FROZEN and speed_valid:
                if (self._uniform_since is not None
                        and t - self._uniform_since >= cfg.hold_ms):
                    self._status = CameraStatus.COVERED

        self._prev_t = t
        return self._status


# --- Image loading ---------------------------------------------------

_BOX = getattr(Image, "BOX", None)
if _BOX is None:  # very new Pillow moved the constant
    _BOX = Image.Resampling.BOX


def grid_from_image(image: Image.Image) -> np.ndarray:
    """Grayscale, then 32x24 box average (spec: PIL Image.BOX)."""
    # Float before averaging: rounded cells would make changing night pictures look frozen.
    small = image.convert("L").convert("F").resize((GRID_W, GRID_H), _BOX)
    return np.asarray(small, dtype=np.float64)


def load_grid(path) -> np.ndarray:
    with Image.open(path) as image:
        return grid_from_image(image)


# --- Clip discovery / processing ------------------------------------

@dataclass(frozen=True)
class FrameRef:
    file: str
    t_ms: int


@dataclass(frozen=True)
class Alarm:
    clip: str
    frame: str
    t_ms: int
    status: CameraStatus


@dataclass
class ClipResult:
    clip: str
    frames: int = 0
    alarms: list[Alarm] = field(default_factory=list)


@dataclass(frozen=True)
class Clip:
    name: str
    folder: Path
    refs: list[FrameRef]


_JPEG_SUFFIXES = {".jpg", ".jpeg"}


def _jpeg_files(folder: Path) -> list[Path]:
    return sorted(p for p in folder.iterdir()
                  if p.is_file() and p.suffix.lower() in _JPEG_SUFFIXES)


def _event_refs(folder: Path) -> list[FrameRef]:
    data = json.loads((folder / "event.json").read_text(encoding="utf-8"))
    return [FrameRef(file=str(f["file"]), t_ms=int(f["tMs"]))
            for f in data["frames"]]


def _plain_refs(folder: Path, fps: float) -> list[FrameRef]:
    if fps <= 0:
        raise ValueError("--fps must be positive")
    step_ms = 1000.0 / fps
    return [FrameRef(file=p.name, t_ms=int(round(i * step_ms)))
            for i, p in enumerate(_jpeg_files(folder))]


def discover_clips(path, fps=None) -> list[Clip]:
    """A clip folder, a plain JPEG folder, or a folder of clip folders."""
    root = Path(path)
    if not root.is_dir():
        raise ValueError(f"not a folder: {path}")
    if (root / "event.json").is_file():
        return [Clip(root.name, root, _event_refs(root))]
    if _jpeg_files(root):
        if fps is None:
            raise ValueError(
                "plain JPEG folder needs --fps to assign frame times")
        return [Clip(root.name, root, _plain_refs(root, fps))]
    clips = []
    for sub in sorted(p for p in root.iterdir() if p.is_dir()):
        if (sub / "event.json").is_file():
            clips.append(Clip(sub.name, sub, _event_refs(sub)))
        elif fps is not None and _jpeg_files(sub):
            clips.append(Clip(sub.name, sub, _plain_refs(sub, fps)))
    if not clips:
        raise ValueError(
            f"no clips found in {path} (need event.json per clip, "
            "or JPEGs with --fps)")
    return clips


def process_clip(clip: Clip, speed_kmh: float,
                 config: CameraCheckConfig | None = None) -> ClipResult:
    """Run one clip with fresh state; return frame count and alarms."""
    checker = CameraCheck(config)
    result = ClipResult(clip=clip.name)
    for ref in clip.refs:
        grid = load_grid(clip.folder / ref.file)
        before = checker.status
        status = checker.update(grid, ref.t_ms, speed_kmh)
        result.frames += 1
        # An alarm is a raised (or escalated) status, not every frame
        # while it merely stays raised.
        if status is not before and status is not CameraStatus.OK:
            result.alarms.append(Alarm(clip.name, ref.file, ref.t_ms, status))
    return result


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="Check camera clips for COVERED / FROZEN at an assumed speed.")
    parser.add_argument("path", help="clip folder, plain JPEG folder, "
                                     "or folder of clip folders")
    parser.add_argument("--speed", type=float, default=30,
                        help="assumed speed in km/h (default: 30)")
    parser.add_argument("--fps", type=float, default=None,
                        help="frame rate for a plain JPEG folder")
    args = parser.parse_args(argv)

    try:
        clips = discover_clips(args.path, fps=args.fps)
        results = [process_clip(c, args.speed) for c in clips]
    except (OSError, ValueError, KeyError, json.JSONDecodeError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    total_frames = 0
    total_alarms: list[Alarm] = []
    for result in results:
        total_frames += result.frames
        total_alarms.extend(result.alarms)
        print(f"clip {result.clip}: frames={result.frames} "
              f"alarms={len(result.alarms)}")
        for alarm in result.alarms:
            print(f"alarm: clip={alarm.clip} frame={alarm.frame} "
                  f"tMs={alarm.t_ms} status={alarm.status.value}")
    print(f"total: clips={len(results)} frames={total_frames} "
          f"alarms={len(total_alarms)}")
    return 1 if total_alarms else 0


if __name__ == "__main__":
    raise SystemExit(main())
