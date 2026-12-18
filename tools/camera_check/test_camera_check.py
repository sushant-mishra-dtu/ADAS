"""Synthetic tests for camera_check (no real clips, no camera)."""

import json

import numpy as np
import pytest
from PIL import Image

from camera_check import (
    CameraCheck,
    CameraCheckConfig,
    CameraStatus,
    discover_clips,
    frame_metrics,
    main,
    process_clip,
)

STEP = 100  # ms between frames


def grid(value):
    return np.full((24, 32), float(value))


def checker(invert=False):
    """High std / texture day-like pattern (contract: std>=25, texture>=4)."""
    cells = ((np.indices((24, 32)).sum(axis=0) + (1 if invert else 0)) % 2) * 255
    return cells.astype(float)


def lamps(offset=0):
    """Dark road (mean<25) but lamps make the percentile range large."""
    g = grid(10)
    g[4:7, 5 + offset:9 + offset] = 255
    g[15:18, 20 - offset:24 - offset] = 220
    return g


def tunnel():
    """Varying bright/dark bands; like checker, not uniform and not same."""
    cols = (np.arange(32) * 40 + np.arange(24)[:, None] * 3) % 256
    return cols.astype(float)


def run(checker_obj, frames, speed=30, t0=0):
    """Feed grids every STEP ms; return statuses."""
    return [checker_obj.update(g, t0 + i * STEP, speed)
            for i, g in enumerate(frames)]


def statuses_until_hold(make_frame):
    c = CameraCheck()
    return run(c, [make_frame() for _ in range(16)])  # t=0..1500


# --- Metrics ---------------------------------------------------------

def test_metrics_day_checker_not_uniform():
    m = frame_metrics(checker())
    assert m.std >= 25 and m.texture >= 4
    assert not m.uniform


def test_metrics_solid_bright_uniform():
    assert frame_metrics(grid(120)).uniform


def test_metrics_dark_solid_uniform_but_dark_lamps_not():
    assert frame_metrics(grid(10)).uniform  # mean<25 and range<4
    m = frame_metrics(lamps())
    assert m.mean < 25 and m.range >= 4
    assert not m.uniform


def test_metrics_dark_range_between_4_and_10_is_not_uniform():
    # 25% of cells at 17, rest at 10: mean<25 and percentile range is 7,
    # which the stricter dark threshold (range<4) must reject.
    g = grid(10)
    g.flat[576:] = 17
    m = frame_metrics(g)
    assert m.mean < 25 and m.range == pytest.approx(7.0)
    assert not m.uniform


def test_metrics_texture_and_percentile_known_values():
    g = np.array([[0.0, 10.0], [20.0, 30.0]])
    m = frame_metrics(g)
    assert m.mean == pytest.approx(15.0)
    assert m.std == pytest.approx(np.std([0, 10, 20, 30]))
    assert m.texture == pytest.approx(15.0)  # horiz 10, vert 20, averaged
    assert m.range == pytest.approx(np.percentile([0, 10, 20, 30], 98)
                                     - np.percentile([0, 10, 20, 30], 2))


# --- Tracker: raising -------------------------------------------------

def test_covered_after_hold_not_before():
    out = statuses_until_hold(lambda: grid(120))
    assert out[14] is CameraStatus.OK       # t=1400 < 1500 ms
    assert out[15] is CameraStatus.COVERED  # t=1500


def test_frozen_textured_identical_after_hold():
    out = statuses_until_hold(checker)
    assert out[14] is CameraStatus.OK
    assert out[15] is CameraStatus.FROZEN


def test_covered_wins_over_frozen():
    # Identical dark frames are both uniform and same.
    out = statuses_until_hold(lambda: grid(5))
    assert out[15] is CameraStatus.COVERED


def test_single_black_frame_does_not_trigger():
    c = CameraCheck()
    assert c.update(grid(0), 0, 30) is CameraStatus.OK
    for i in range(1, 10):  # one black frame among moving textured frames
        assert c.update(checker(i % 2), i * STEP, 30) is CameraStatus.OK


def test_night_with_moving_lamps_and_tunnel_do_not_trigger():
    c = CameraCheck()
    frames = [lamps(i % 3) for i in range(30)] + [
        np.roll(tunnel(), i, axis=1) for i in range(30)]
    t = 0
    for g in frames:
        assert c.update(g, t, 30) is CameraStatus.OK
        t += STEP


def test_black_road_with_a_few_small_lamps_does_not_trigger():
    rng = np.random.default_rng(1)
    frames = []
    for i in range(30):
        g = 5 + rng.random((24, 32))
        g[8, [i % 8, 8 + i % 8, 16 + i % 8]] += 60  # 3 of 768 cells
        assert frame_metrics(g).range < 4  # the percentiles do not see them
        frames.append(g)
    assert all(s is CameraStatus.OK for s in run(CameraCheck(), frames))


def test_stopped_and_no_speed_do_not_trigger():
    for speed in (0, 9, None):
        c = CameraCheck()
        out = run(c, [grid(120) for _ in range(30)], speed=speed)
        assert all(s is CameraStatus.OK for s in out)


def test_valid_speed_restarts_timer_after_stop():
    c = CameraCheck()
    run(c, [grid(120)] * 20, speed=0)          # t=0..1900, timers off
    out = run(c, [grid(120)] * 16, speed=30, t0=2000)
    assert out[14] is CameraStatus.OK          # streak restarts at 2000
    assert out[15] is CameraStatus.COVERED     # 2000+1500


def test_gap_and_non_increasing_time_restart_timers():
    c = CameraCheck()
    run(c, [grid(120)] * 11)                   # t=0..1000
    # Gap of 1001 ms restarts; must hold a full holdMs from there.
    assert c.update(grid(120), 2001, 30) is CameraStatus.OK
    out = run(c, [grid(120)] * 15, speed=30, t0=2101)  # ..3501
    assert out[-1] is CameraStatus.COVERED     # 2001+1500=3501

    c = CameraCheck()
    run(c, [grid(120)] * 11)
    assert c.update(grid(120), 1000, 30) is CameraStatus.OK  # same t: restart
    out = run(c, [grid(120)] * 15, speed=30, t0=1100)
    assert out[-1] is CameraStatus.COVERED


# --- Tracker: recovery / transitions ---------------------------------

def test_covered_recovers_after_recover_ms_of_changing_frames():
    c = CameraCheck()
    run(c, [grid(120)] * 16)                       # COVERED at 1500
    out = run(c, [checker(i % 2) for i in range(6)], t0=1600)  # 1600..2100
    assert out[4] is CameraStatus.COVERED          # 400 ms < recoverMs
    assert out[5] is CameraStatus.OK               # 500 ms


def test_frozen_recovers_when_frames_keep_changing():
    c = CameraCheck()
    run(c, [checker(0)] * 16)                      # FROZEN at 1500
    out = run(c, [checker(1 - i % 2) for i in range(6)], t0=1600)
    assert out[4] is CameraStatus.FROZEN
    assert out[5] is CameraStatus.OK


def test_recovery_counts_even_when_stopped():
    # Once raised the status depends on the picture only.
    c = CameraCheck()
    run(c, [grid(120)] * 16)
    out = run(c, [checker(i % 2) for i in range(6)], speed=0, t0=1600)
    assert out[-1] is CameraStatus.OK


def test_covered_never_turns_into_frozen():
    c = CameraCheck()
    run(c, [grid(120)] * 16)                       # COVERED
    # Static textured picture: neither recovery (it is "same") nor FROZEN.
    out = run(c, [checker(0)] * 20, t0=1600)
    assert all(s is CameraStatus.COVERED for s in out)


def test_uniform_recovery_frame_does_not_count():
    c = CameraCheck()
    run(c, [checker(0)] * 16)                      # FROZEN
    out = run(c, [grid(100 + i * 20) for i in range(6)], t0=1600)
    # Uniform changed frames block recovery (needs neither uniform nor same).
    assert all(s is not CameraStatus.OK for s in out)


# --- CLI over synthetic JPEG clips ------------------------------------

def save_array(folder, name, array):
    Image.fromarray(np.clip(array, 0, 255).astype(np.uint8)).save(folder / name)


def image_array(kind, i=0):
    if kind == "covered":
        return np.full((48, 64), 120)
    if kind == "frozen":
        blocks = ((np.indices((48, 64)).sum(axis=0) // 8) % 2) * 200 + 30
        return blocks
    if kind == "moving":  # textured and changing every frame
        shift = (i * 7) % 64
        base = ((np.indices((48, 64)).sum(axis=0) // 8) % 2) * 200 + 30
        return np.roll(base, shift, axis=1)
    if kind == "black":
        return np.zeros((48, 64))
    raise ValueError(kind)


def write_event_clip(folder, kind, count=21):
    folder.mkdir(parents=True)
    refs = []
    for i in range(count):
        name = f"frame_{i:04d}.jpg"
        save_array(folder, name, image_array(kind, i))
        refs.append({"file": name, "tMs": i * STEP})
    (folder / "event.json").write_text(json.dumps({"frames": refs}))


def write_plain_clip(folder, kind, count=21):
    folder.mkdir(parents=True)
    for i in range(count):
        save_array(folder, f"frame_{i:04d}.jpg", image_array(kind, i))


def test_cli_event_clip_covered_exit_1(tmp_path, capsys):
    clip = tmp_path / "clips" / "covered_clip"
    write_event_clip(clip, "covered")
    assert main([str(tmp_path / "clips")]) == 1
    out = capsys.readouterr().out
    assert "clip covered_clip: frames=21 alarms=1" in out
    assert "alarm: clip=covered_clip frame=frame_0015.jpg tMs=1500 status=COVERED" in out
    assert "total: clips=1 frames=21 alarms=1" in out


def test_cli_plain_jpegs_with_fps_frozen(tmp_path, capsys):
    folder = tmp_path / "plain"
    write_plain_clip(folder, "frozen")
    assert main([str(folder), "--fps", "10"]) == 1
    out = capsys.readouterr().out
    assert "status=FROZEN" in out
    assert "frames=21 alarms=1" in out


def test_cli_moving_textured_no_alarm_exit_0(tmp_path, capsys):
    folder = tmp_path / "plain"
    write_plain_clip(folder, "moving")
    assert main([str(folder), "--fps", "10"]) == 0
    out = capsys.readouterr().out
    assert "alarms=0" in out and "alarm:" not in out


def test_cli_stopped_speed_no_alarm(tmp_path, capsys):
    clip = tmp_path / "covered_clip"
    write_event_clip(clip, "covered")
    assert main([str(clip), "--speed", "0"]) == 0
    assert "alarms=0" in capsys.readouterr().out


def test_cli_single_black_frame_no_alarm(tmp_path, capsys):
    clip = tmp_path / "black_clip"
    write_event_clip(clip, "black", count=1)
    assert main([str(clip)]) == 0
    assert "frames=1 alarms=0" in capsys.readouterr().out


def test_cli_folder_of_clips_totals(tmp_path, capsys):
    write_event_clip(tmp_path / "clips" / "bad", "covered")
    write_event_clip(tmp_path / "clips" / "ok", "moving")
    assert main([str(tmp_path / "clips")]) == 1
    out = capsys.readouterr().out
    assert "clip bad: frames=21 alarms=1" in out
    assert "clip ok: frames=21 alarms=0" in out
    assert "total: clips=2 frames=42 alarms=1" in out


def test_cli_state_restarts_per_clip(tmp_path):
    # A covered clip followed by one black frame must not bleed state.
    write_event_clip(tmp_path / "clips" / "a", "covered")
    write_event_clip(tmp_path / "clips" / "b", "black", count=1)
    results = [process_clip(c, 30) for c in discover_clips(tmp_path / "clips")]
    assert [r.clip for r in results] == ["a", "b"]
    assert len(results[0].alarms) == 1
    assert results[1].alarms == []
