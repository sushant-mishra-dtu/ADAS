#!/usr/bin/env python3
"""Tests for cloud/triage/jev_triage.py — mocked Jev /v1/systemone, firewall, curation.

Zero network calls: all tests inject a deterministic in-memory transport into
`JevClient`.

Run:  python3 -m unittest discover -s cloud/tests -v
"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from triage.jev_triage import (  # noqa: E402
    FirewallViolationError,
    JevClient,
    JevError,
    build_data_uri,
    triage_clip,
)

FAKE_JPEG = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xd9"


def _packet(labels=("car",), speed=45):
    return {
        "timestampMs": 1_700_000_000_000,
        "deviceModel": "SM-A556E",
        "speedKmh": speed,
        "detections": [{"label": lbl, "confidence": 0.65} for lbl in labels],
    }


def _mock_client(
    *,
    score_val=0.85,
    weather="clear",
    lighting="day",
    road_type="urban_marked",
    severity="high",
    rare="none",
    recorded=None,
):
    calls = recorded if recorded is not None else []

    def transport(url, headers, payload):
        calls.append({"url": url, "headers": dict(headers), "payload": dict(payload)})
        prim = payload["primitive"]
        prompt = payload["prompt"].lower()
        if prim == "score":
            return {"score": score_val}
        if prim == "choice":
            if "weather" in prompt:
                return {"choice": weather}
            if "lighting" in prompt:
                return {"choice": lighting}
            if "road type" in prompt:
                return {"choice": road_type}
            if "severity" in prompt:
                return {"choice": severity}
            return {"choice": "unknown"}
        if prim == "noul":
            return {"result": rare}
        raise AssertionError(f"Unexpected primitive: {prim}")

    return JevClient(api_key="ts-test-key", base_url="https://jev.local", transport=transport)


class TestJevClientHeadersAndFirewall(unittest.TestCase):

    def test_image_calls_include_danger_zone_header_and_bearer_auth(self):
        calls = []
        client = _mock_client(recorded=calls)
        val = client.score("Rate hazard", images=[FAKE_JPEG])
        self.assertAlmostEqual(val, 0.85)
        self.assertEqual(len(calls), 1)
        c = calls[0]
        self.assertEqual(c["url"], "https://jev.local/v1/systemone")
        self.assertEqual(c["headers"]["Authorization"], "Bearer ts-test-key")
        self.assertEqual(c["headers"]["TypeSafe-Danger-Zone-Images"], "true")
        self.assertEqual(c["payload"]["images"], [build_data_uri(FAKE_JPEG)])

    def test_text_only_call_omits_danger_zone_image_header(self):
        calls = []
        client = _mock_client(recorded=calls)
        client.score("Rate hazard text only")
        self.assertNotIn("TypeSafe-Danger-Zone-Images", calls[0]["headers"])
        self.assertNotIn("images", calls[0]["payload"])

    def test_box_and_bbox_primitives_are_blocked_by_firewall(self):
        client = _mock_client()
        for bad in ("box", "boxes", "bbox", "detect", "BOX"):
            with self.subTest(primitive=bad):
                with self.assertRaises(FirewallViolationError):
                    client.call_primitive(bad, "Draw boxes around cars", images=[FAKE_JPEG])

    def test_score_is_clamped_to_unit_interval(self):
        self.assertEqual(_mock_client(score_val=1.7).score("x"), 1.0)
        self.assertEqual(_mock_client(score_val=-0.2).score("x"), 0.0)

    def test_missing_api_key_without_mock_transport_raises(self):
        client = JevClient(api_key="")
        with self.assertRaises(JevError):
            client.score("test")


class TestTriageRoutingAndMining(unittest.TestCase):

    def test_uncertain_score_routes_to_human_review(self):
        client = _mock_client(score_val=0.52, severity="medium")
        res = triage_clip(_packet(["car"]), [FAKE_JPEG], client, reason="CAR AHEAD")
        self.assertEqual(res["alert_verdict"], "uncertain")
        self.assertEqual(res["review_status"], "human_review")
        self.assertTrue(res["mine_for_teacher"])
        self.assertIn("uncertain_fcw_score", res["mining_reasons"])
        self.assertTrue(res["firewall"]["curator_only"])
        self.assertTrue(res["firewall"]["box_labels_disallowed"])

    def test_high_score_confirmed_hazard_clean_day_not_mined(self):
        client = _mock_client(
            score_val=0.91, weather="clear", lighting="day",
            road_type="highway", severity="high", rare="none",
        )
        res = triage_clip(_packet(["car"]), [FAKE_JPEG], client, reason="CAR AHEAD")
        self.assertEqual(res["alert_verdict"], "confirmed_hazard")
        self.assertEqual(res["review_status"], "confirmed")
        self.assertFalse(res["mine_for_teacher"])
        self.assertEqual(res["mining_reasons"], [])

    def test_low_score_false_positive_with_alert_is_curated_as_hard_negative(self):
        client = _mock_client(score_val=0.12, severity="none")
        res = triage_clip(_packet(["truck"]), [FAKE_JPEG], client, reason="TRUCK AHEAD")
        self.assertEqual(res["alert_verdict"], "false_positive")
        self.assertEqual(res["review_status"], "curated_for_teacher")
        self.assertTrue(res["mine_for_teacher"])
        self.assertIn("hard_negative_fp", res["mining_reasons"])

    def test_low_score_without_alert_or_rare_classes_is_auto_dropped(self):
        client = _mock_client(score_val=0.05, severity="none")
        res = triage_clip(_packet([]), [FAKE_JPEG], client, reason="")
        self.assertEqual(res["alert_verdict"], "false_positive")
        self.assertEqual(res["review_status"], "auto_dropped")
        self.assertFalse(res["mine_for_teacher"])

    def test_mines_weak_classes_and_hard_conditions(self):
        client = _mock_client(
            score_val=0.82,
            weather="rain",
            lighting="night",
            road_type="unmarked_road",
            severity="high",
            rare=["animal", "traffic_light"],
        )
        res = triage_clip(_packet(["vehicle_fallback"]), [FAKE_JPEG], client)
        self.assertTrue(res["mine_for_teacher"])
        self.assertEqual(
            set(res["rare_classes"]),
            {"animal", "traffic_light", "vehicle_fallback"},
        )
        for expected in (
            "rare_class:animal",
            "rare_class:traffic_light",
            "rare_class:vehicle_fallback",
            "hard_condition:night",
            "hard_condition:rain",
            "hard_condition:unmarked_road",
        ):
            self.assertIn(expected, res["mining_reasons"])

    def test_empty_keyframes_rejected(self):
        with self.assertRaises(ValueError):
            triage_clip(_packet(), [], _mock_client())


if __name__ == "__main__":
    unittest.main(verbosity=2)
