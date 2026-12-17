#!/usr/bin/env python3
"""
jev_triage.py — TypeSafe AI Jev active-learning triage client (stdlib only).

Calls `POST /v1/systemone` with `TYPESAFE_API_KEY` and
`TypeSafe-Danger-Zone-Images: true` using the `score`, `choice`, and `noul`
primitives to:
  1. Verify on-device FCW / DANGER alerts vs. false positives, routing
     uncertain scores (`0.3 <= score <= 0.7`) to human review.
  2. Mine weak/rare classes (`traffic_light`, `animal`, `vehicle_fallback`) and
     hard driving conditions (`night`, `rain`, `unmarked_road`) for the local
     active-learning queue.
  3. Extract structured scene attributes (`weather`, `lighting`, `road_type`,
     `hazard_severity`) to enrich `cloud/scene_graph/annotate.py`.

LICENSE / TOS FIREWALL (enforced in code):
  Jev is strictly a **frame curator and active-learning filter** — never a
  commercial dense bounding-box ground-truth labeler. Calling `box` / `bbox` /
  `detect` primitives is rejected with `FirewallViolationError`. Curated frames
  go to a local Apache-2.0 teacher (`RF-DETR-Large`) + human spot-check ->
  COCO dataset -> `training/train_v2.py --arch libreyolo`.
"""
import argparse
import base64
import json
import os
import sys
import urllib.error
import urllib.request
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence

DEFAULT_BASE_URL = "https://api.typesafe.ai"
SYSTEMONE_PATH = "/v1/systemone"
DEFAULT_MODEL = "jev-latest"

# Primitives banned by the commercial/ToS firewall.
FORBIDDEN_PRIMITIVES = frozenset({"box", "boxes", "bbox", "bboxes", "detect", "localize"})

# Weak IDD classes and challenging driving conditions prioritized for mining.
WEAK_CLASSES = frozenset({"traffic_light", "animal", "vehicle_fallback"})
HARD_CONDITIONS = frozenset({"night", "rain", "unmarked_road"})

WEATHER_OPTIONS = ("clear", "rain", "fog", "overcast", "unknown")
LIGHTING_OPTIONS = ("day", "dusk_dawn", "night", "unknown")
ROAD_TYPE_OPTIONS = ("highway", "urban_marked", "unmarked_road", "intersection", "unknown")
SEVERITY_OPTIONS = ("none", "low", "medium", "high")

FIREWALL_PROVENANCE = {
    "curator_only": True,
    "box_labels_disallowed": True,
    "teacher_pipeline": (
        "local Apache-2.0 RF-DETR-Large + human spot-check -> "
        "training/train_v2.py --arch libreyolo"
    ),
}

TransportFn = Callable[[str, Dict[str, str], Dict[str, Any]], Dict[str, Any]]


class JevError(RuntimeError):
    """Raised when the Jev API returns an error or invalid response."""


class FirewallViolationError(JevError):
    """Raised if code attempts to call a disallowed Jev primitive (e.g. box)."""


def build_data_uri(image_bytes: bytes, mime: str = "image/jpeg") -> str:
    """Encode raw image bytes as a base64 data URI."""
    if not image_bytes:
        raise ValueError("image_bytes must be non-empty")
    b64 = base64.b64encode(image_bytes).decode("ascii")
    return f"data:{mime};base64,{b64}"


def build_image_asset(image_bytes: bytes, fmt: str = "jpeg") -> Dict[str, Any]:
    """Encode raw image bytes as a `/v1/systemone` asset entry."""
    if not image_bytes:
        raise ValueError("image_bytes must be non-empty")
    return {
        "type": "image",
        "format": fmt.lower(),
        "data_base64": base64.b64encode(image_bytes).decode("ascii"),
    }


def _default_transport(
    url: str,
    headers: Dict[str, str],
    payload: Dict[str, Any],
    timeout: float = 30.0,
) -> Dict[str, Any]:
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(url, data=data, method="POST")
    for k, v in headers.items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")
        raise JevError(f"Jev HTTP {e.code}: {detail}") from e
    except urllib.error.URLError as e:
        raise JevError(f"Jev connection failed: {e.reason}") from e
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError as e:
        raise JevError(f"Jev returned invalid JSON: {e}") from e
    if not isinstance(parsed, dict):
        raise JevError("Jev response must be a JSON object")
    return parsed


class JevClient:
    """Minimal stdlib client for TypeSafe AI Jev (`POST /v1/systemone`)."""

    def __init__(
        self,
        api_key: Optional[str] = None,
        base_url: Optional[str] = None,
        model: Optional[str] = None,
        timeout: float = 30.0,
        transport: Optional[TransportFn] = None,
    ):
        self.api_key = (
            api_key if api_key is not None else os.environ.get("TYPESAFE_API_KEY", "").strip()
        )
        raw_base = (
            base_url
            if base_url is not None
            else os.environ.get("TYPESAFE_BASE_URL", DEFAULT_BASE_URL)
        )
        self.base_url = raw_base.rstrip("/")
        self.model = (
            model
            if model is not None
            else os.environ.get("TYPESAFE_MODEL", DEFAULT_MODEL).strip() or DEFAULT_MODEL
        )
        self.timeout = timeout
        self._transport = transport

    @property
    def endpoint(self) -> str:
        return f"{self.base_url}{SYSTEMONE_PATH}"

    def evaluate(
        self,
        state: Any,
        questions: Dict[str, Dict[str, Any]],
        *,
        images: Sequence[bytes] = (),
        extra: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        """Evaluate typed System One questions (`score`, `choice`, `noul`) against `state`."""
        if not questions:
            raise ValueError("questions must be non-empty")
        for q_name, q_spec in questions.items():
            prim = str(q_spec.get("type", "")).strip().lower()
            if prim in FORBIDDEN_PRIMITIVES:
                raise FirewallViolationError(
                    f"Primitive '{prim}' (question '{q_name}') is blocked by the ADAS "
                    "commercial firewall. Use Jev strictly for curation/triage "
                    "(score, choice, noul), never for dense bounding-box ground-truth labels."
                )
            if prim not in ("score", "choice", "noul"):
                raise ValueError(f"Unsupported Jev primitive: {prim!r}")
        if not self.api_key and self._transport is None:
            raise JevError("TYPESAFE_API_KEY is required for live Jev requests")

        assets: Dict[str, Dict[str, Any]] = {}
        payload_state = state
        if images:
            assets = {f"frame_{idx}": build_image_asset(img) for idx, img in enumerate(images)}
            frame_ids = list(assets.keys())
            if isinstance(state, dict):
                payload_state = dict(state)
                payload_state.setdefault("frames", frame_ids)
            else:
                payload_state = {"context": state, "frames": frame_ids}

        payload: Dict[str, Any] = {
            "model": self.model,
            "state": payload_state,
            "questions": questions,
        }
        if assets:
            payload["assets"] = assets
        if extra:
            payload.update(extra)

        headers: Dict[str, str] = {
            "Content-Type": "application/json",
        }
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        if images:
            headers["TypeSafe-Danger-Zone-Images"] = "true"

        if self._transport is not None:
            return self._transport(self.endpoint, headers, payload)
        return _default_transport(self.endpoint, headers, payload, timeout=self.timeout)

    def call_primitive(
        self,
        primitive: str,
        prompt: str,
        *,
        images: Sequence[bytes] = (),
        options: Optional[Sequence[str]] = None,
        criteria: Optional[Sequence[str]] = None,
        extra: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        """Invoke a single permitted Jev primitive (`score`, `choice`, or `noul`)."""
        prim = primitive.strip().lower()
        q_spec: Dict[str, Any] = {
            "type": prim,
            "instructions": prompt,
        }
        if options is not None:
            q_spec["criteria"] = {opt: opt for opt in options}
        elif criteria is not None:
            q_spec["criteria"] = (
                {opt: opt for opt in criteria} if prim == "choice" else list(criteria)
            )
        elif prim == "score":
            q_spec["criteria"] = ["0.0 (none / false positive)", "1.0 (clear real hazard)"]

        resp = self.evaluate("", {"q": q_spec}, images=images, extra=extra)
        answers = resp.get("answers")
        if isinstance(answers, dict) and isinstance(answers.get("q"), dict):
            return answers["q"]
        return resp

    def score(
        self,
        prompt: str,
        *,
        images: Sequence[bytes] = (),
        criteria: Optional[Sequence[str]] = None,
    ) -> float:
        """Return a numeric score normalized to [0.0, 1.0]."""
        levels = list(criteria) if criteria is not None else [
            "False positive or no road-user hazard",
            "Uncertain or ambiguous hazard",
            "Clear forward-collision or road-user hazard",
        ]
        resp = self.call_primitive("score", prompt, images=images, criteria=levels)
        raw = _extract_value(resp, ("score", "result", "value"))
        try:
            val = float(raw)
        except (TypeError, ValueError) as e:
            raise JevError(f"Non-numeric score response: {resp!r}") from e
        denom = max(1, len(levels) - 1)
        return max(0.0, min(1.0, val / denom))

    def choice(
        self,
        prompt: str,
        options: Sequence[str],
        *,
        images: Sequence[bytes] = (),
        default: str = "unknown",
    ) -> str:
        """Select one label from `options`."""
        if not options:
            raise ValueError("options must be non-empty")
        resp = self.call_primitive("choice", prompt, images=images, options=options)
        raw = _extract_value(resp, ("choice", "result", "value"))
        if isinstance(raw, str):
            norm = raw.strip().lower()
            for opt in options:
                if opt.lower() == norm:
                    return opt
        return default if default in options else options[-1]

    def noul(self, prompt: str, *, images: Sequence[bytes] = ()) -> float:
        """Invoke the `noul` primitive and return its calibrated probability in [0.0, 1.0]."""
        resp = self.call_primitive("noul", prompt, images=images)
        raw = _extract_value(resp, ("noul", "result", "value"))
        try:
            val = float(raw)
        except (TypeError, ValueError) as e:
            raise JevError(f"Non-numeric noul response: {resp!r}") from e
        return max(0.0, min(1.0, val))


def _extract_value(resp: Dict[str, Any], keys: Iterable[str]) -> Any:
    for key in keys:
        if key in resp and resp[key] is not None:
            return resp[key]
    return None


def _parse_noul_tags(raw: Any, allowed: Iterable[str]) -> List[str]:
    """Normalize a `noul` response (list, comma string, or dict of flags) to tags."""
    allowed_map = {a.lower(): a for a in allowed}
    found: List[str] = []

    def add(token: str) -> None:
        key = token.strip().lower().replace(" ", "_")
        if key in allowed_map and allowed_map[key] not in found:
            found.append(allowed_map[key])

    if isinstance(raw, list):
        for item in raw:
            if isinstance(item, str):
                add(item)
    elif isinstance(raw, dict):
        for k, v in raw.items():
            if v:
                add(str(k))
    elif isinstance(raw, str):
        cleaned = raw.strip().lower()
        if cleaned not in ("", "none", "null", "false", "no"):
            for part in cleaned.replace(";", ",").split(","):
                add(part)
    return found


def triage_clip(
    packet: Dict[str, Any],
    keyframes: Sequence[bytes],
    client: JevClient,
    *,
    reason: str = "",
    low_threshold: float = 0.3,
    high_threshold: float = 0.7,
) -> Dict[str, Any]:
    """Run active-learning curation & scene tagging over redacted clip keyframes.

    - Scores FCW/DANGER alert authenticity (`< 0.3` false positive, `0.3..0.7`
      uncertain -> human review, `> 0.7` confirmed hazard).
    - Mines weak/rare classes (`traffic_light`, `animal`, `vehicle_fallback`)
      and hard driving conditions (`night`, `rain`, `unmarked_road`).
    - Returns structured scene attributes for `cloud/scene_graph/annotate.py`.
    """
    if not keyframes:
        raise ValueError("triage_clip requires at least one redacted keyframe")

    dets = packet.get("detections") or []
    det_labels = sorted({str(d.get("label", "")).strip().lower() for d in dets if d.get("label")})
    speed = packet.get("speedKmh")
    context = (
        f"Reported alert: {reason or 'anomaly'}; "
        f"detections: {', '.join(det_labels) or 'none'}; "
        f"ego speed: {speed if speed is not None else 'unknown'} km/h."
    )

    score_criteria = [
        "False positive from dashboard, A-pillar, reflections, or empty road",
        "Uncertain or ambiguous road-user hazard",
        "Clear forward-collision or road-user hazard",
    ]
    questions: Dict[str, Dict[str, Any]] = {
        "hazard_score": {
            "type": "score",
            "instructions": (
                "Rate the probability that these dashcam frames show a real "
                "forward-collision or road-user hazard (not a false positive from "
                f"dashboard, A-pillar, reflections, or irrelevant background). {context}"
            ),
            "criteria": score_criteria,
        },
        "weather": {
            "type": "choice",
            "instructions": "Classify the dominant weather visible in these road dashcam frames.",
            "criteria": {opt: opt.replace("_", " ") for opt in WEATHER_OPTIONS},
        },
        "lighting": {
            "type": "choice",
            "instructions": "Classify the ambient lighting condition in these road dashcam frames.",
            "criteria": {opt: opt.replace("_", " ") for opt in LIGHTING_OPTIONS},
        },
        "road_type": {
            "type": "choice",
            "instructions": "Classify the road type visible in these Indian dashcam frames.",
            "criteria": {opt: opt.replace("_", " ") for opt in ROAD_TYPE_OPTIONS},
        },
        "hazard_severity": {
            "type": "choice",
            "instructions": f"Classify the overall driving hazard severity in these frames. {context}",
            "criteria": {opt: opt.replace("_", " ") for opt in SEVERITY_OPTIONS},
        },
    }
    for cls in sorted(WEAK_CLASSES):
        questions[f"rare_{cls}"] = {
            "type": "noul",
            "instructions": f"Is a '{cls}' clearly visible in these road dashcam frames?",
        }

    resp = client.evaluate(
        {
            "reported_alert": reason or "anomaly",
            "detections": det_labels,
            "ego_speed_kmh": speed,
        },
        questions,
        images=keyframes,
    )
    answers = resp.get("answers")
    if not isinstance(answers, dict):
        raise JevError(f"Jev response missing 'answers' object: {resp!r}")

    def _pick_choice(key: str, options: Sequence[str], default: str = "unknown") -> str:
        ans = answers.get(key) or {}
        raw = _extract_value(ans, ("choice", "result", "value"))
        if isinstance(raw, str):
            norm = raw.strip().lower()
            for opt in options:
                if opt.lower() == norm:
                    return opt
        return default if default in options else options[-1]

    raw_score = _extract_value(answers.get("hazard_score") or {}, ("score", "result", "value"))
    try:
        hazard_score = max(0.0, min(1.0, float(raw_score) / max(1, len(score_criteria) - 1)))
    except (TypeError, ValueError) as e:
        raise JevError(f"Non-numeric hazard_score in response: {answers.get('hazard_score')!r}") from e

    if hazard_score < low_threshold:
        alert_verdict = "false_positive"
        review_status = "auto_dropped"
    elif hazard_score <= high_threshold:
        alert_verdict = "uncertain"
        review_status = "human_review"
    else:
        alert_verdict = "confirmed_hazard"
        review_status = "confirmed"

    weather = _pick_choice("weather", WEATHER_OPTIONS)
    lighting = _pick_choice("lighting", LIGHTING_OPTIONS)
    road_type = _pick_choice("road_type", ROAD_TYPE_OPTIONS)
    hazard_severity = _pick_choice("hazard_severity", SEVERITY_OPTIONS, default="low")

    rare_classes: List[str] = []
    for cls in sorted(WEAK_CLASSES):
        ans = answers.get(f"rare_{cls}") or {}
        prob = _extract_value(ans, ("noul", "result", "value"))
        try:
            if prob is not None and float(prob) >= 0.5:
                rare_classes.append(cls)
        except (TypeError, ValueError):
            continue
    # Also include weak classes flagged by the on-device detector so low-score
    # edge candidates aren't lost.
    for lbl in det_labels:
        if lbl in WEAK_CLASSES and lbl not in rare_classes:
            rare_classes.append(lbl)

    mining_reasons: List[str] = []
    if alert_verdict == "uncertain":
        mining_reasons.append("uncertain_fcw_score")
    elif alert_verdict == "false_positive" and (reason or det_labels):
        mining_reasons.append("hard_negative_fp")
    for cls in rare_classes:
        mining_reasons.append(f"rare_class:{cls}")
    if lighting == "night":
        mining_reasons.append("hard_condition:night")
    if weather == "rain":
        mining_reasons.append("hard_condition:rain")
    if road_type == "unmarked_road":
        mining_reasons.append("hard_condition:unmarked_road")

    mine_for_teacher = bool(mining_reasons)
    if review_status == "auto_dropped" and mine_for_teacher:
        # Hard negatives and rare/hard-condition frames still enter the curation queue.
        review_status = "curated_for_teacher"

    return {
        "hazard_score": round(hazard_score, 4),
        "alert_verdict": alert_verdict,
        "review_status": review_status,
        "scene_attributes": {
            "weather": weather,
            "lighting": lighting,
            "road_type": road_type,
            "hazard_severity": hazard_severity,
        },
        "rare_classes": rare_classes,
        "mine_for_teacher": mine_for_teacher,
        "mining_reasons": mining_reasons,
        "firewall": dict(FIREWALL_PROVENANCE),
    }


def main() -> None:
    ap = argparse.ArgumentParser(
        description="Run TypeSafe Jev curation/triage on a stored redacted clip directory."
    )
    ap.add_argument("--clip-dir", required=True, help="Directory with clip_meta.json + *.jpg")
    ap.add_argument("--out", default=None, help="Optional JSON output path")
    args = ap.parse_args()

    meta_path = os.path.join(args.clip_dir, "clip_meta.json")
    packet: Dict[str, Any] = {}
    reason = ""
    if os.path.isfile(meta_path):
        with open(meta_path, "r", encoding="utf-8") as f:
            meta = json.load(f)
        packet = meta.get("packet") or {}
        reason = meta.get("reason") or ""

    jpgs = sorted(
        os.path.join(args.clip_dir, name)
        for name in os.listdir(args.clip_dir)
        if name.lower().endswith((".jpg", ".jpeg"))
    )
    if not jpgs:
        raise SystemExit(f"No JPEG keyframes found in {args.clip_dir}")

    keyframes = []
    for p in jpgs[:3]:
        with open(p, "rb") as f:
            keyframes.append(f.read())

    client = JevClient()
    result = triage_clip(packet, keyframes, client, reason=reason)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as f:
            json.dump(result, f, indent=2)
    else:
        json.dump(result, sys.stdout, indent=2)
        print()


if __name__ == "__main__":
    main()
