#!/usr/bin/env python3
"""ADAS cloud ingestion service (Phase 4 scaffold) — model-agnostic, multi-tenant.

The server-side counterpart to the on-device `UploadClient`. Receives anomaly
packets from the app, persists them to a SQLite "data lake" (+ a JSONL append
log), and serves a minimal B2B dashboard and query API.

MODEL-AGNOSTIC / LICENSE FIREWALL: this service only stores the detection *labels*
the device chose to send. It never runs, loads, or depends on the detector or the
IDD model, so it does not trigger the IDD non-commercial license. It is plumbing
that will plug into a v2 model unchanged.

B2B tenancy: every request carries an API key (X-API-Key header, or ?key= for the
browser dashboard). Keys map to tenants; each tenant sees only its own rows. Keys
come from the ADAS_API_KEYS env var: "key1:tenantA,key2:tenantB,adminkey:*"
("*" = admin, sees all tenants). With no env var set, a dev key is generated and
printed at startup so local testing works out of the box.

Stdlib only — no pip installs. Production upgrade path (see README): FastAPI +
object storage (S3/GCS) for raw clips + Postgres/BigQuery for the lake + real
authn/z (OIDC) instead of static keys.

Run:  ADAS_API_KEYS="demo:acme" python3 server.py [--port 8000]
"""
import argparse
import base64
import hashlib
import html
import json
import os
import re
import secrets
import sqlite3
import sys
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs, unquote

HERE = os.path.dirname(os.path.abspath(__file__))
DATA_DIR = os.path.join(HERE, "data")
DB_PATH = os.path.join(DATA_DIR, "anomalies.db")
LAKE_PATH = os.path.join(DATA_DIR, "anomalies.jsonl")

# Optional overrides (when None, derived dynamically from DATA_DIR so test
# harnesses that redirect DATA_DIR never leak into cloud/ingestion/data/).
CLIPS_DIR = None
CLIPS_LAKE_PATH = None
MODELS_DIR = None

# Optional server-side triage hook: fn(packet, keyframe_bytes_list, reason) -> dict | None.
# Left None at import time so offline runs/tests never make network calls; `main()`
# auto-enables Jev triage when TYPESAFE_API_KEY is set (unless --no-triage is passed).
TRIAGE_HOOK = None


def build_jev_triage_hook(api_key=None, max_keyframes=3):
    """Build a TRIAGE_HOOK backed by `cloud/triage/jev_triage.py` (TypeSafe Jev)."""
    cloud_dir = os.path.dirname(HERE)
    if cloud_dir not in sys.path:
        sys.path.insert(0, cloud_dir)
    from triage.jev_triage import JevClient, JevError, triage_clip

    client = JevClient(api_key=api_key)

    def _hook(packet, keyframes, reason):
        if not keyframes:
            return None
        try:
            return triage_clip(packet, keyframes[:max_keyframes], client, reason=reason)
        except JevError as e:
            print(f"[{_now_iso()}] WARNING: Jev triage failed: {e}", file=sys.stderr, flush=True)
            return None

    return _hook

MAX_CLIP_BODY_BYTES = 12 * 1024 * 1024  # 12 MiB cap per clip upload
MAX_KEYFRAMES_PER_CLIP = 16
SAFE_NAME_RE = re.compile(r"^[A-Za-z0-9._-]{1,128}$")

# key -> tenant ("*" tenant = admin, sees everything)
API_KEYS: dict = {}


def _clips_dir():
    return CLIPS_DIR if CLIPS_DIR is not None else os.path.join(DATA_DIR, "clips")


def _clips_lake_path():
    return CLIPS_LAKE_PATH if CLIPS_LAKE_PATH is not None else os.path.join(DATA_DIR, "clips.jsonl")


def _models_dir():
    return MODELS_DIR if MODELS_DIR is not None else os.path.join(DATA_DIR, "models")


def _sanitize_name(raw, field="name"):
    if not isinstance(raw, str):
        raise ValueError(f"{field} must be a string")
    val = raw.strip()
    if not val or val in (".", "..") or ".." in val or not SAFE_NAME_RE.match(val):
        raise ValueError(f"invalid {field}: {raw!r}")
    return val


def _sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 16), b""):
            h.update(chunk)
    return h.hexdigest()


def load_keys():
    raw = os.environ.get("ADAS_API_KEYS", "").strip()
    if raw:
        for pair in raw.split(","):
            key, _, tenant = pair.strip().partition(":")
            if key:
                API_KEYS[key] = tenant or "default"
    else:
        dev = "dev-" + secrets.token_hex(8)
        API_KEYS[dev] = "*"
        print(f"WARNING: ADAS_API_KEYS not set — generated dev admin key: {dev}", flush=True)


# ── Storage ──────────────────────────────────────────────────────────────────

def init_db():
    os.makedirs(DATA_DIR, exist_ok=True)
    con = sqlite3.connect(DB_PATH)
    con.execute(
        """CREATE TABLE IF NOT EXISTS anomalies (
               id            INTEGER PRIMARY KEY AUTOINCREMENT,
               ts_ms         INTEGER,
               device_model  TEXT,
               speed_kmh     INTEGER,
               latitude      REAL,
               longitude     REAL,
               accuracy_m    REAL,
               detections    TEXT,
               n_detections  INTEGER,
               received_at   TEXT
           )"""
    )
    # Migration: add the tenant column to pre-tenancy databases.
    cols = [r[1] for r in con.execute("PRAGMA table_info(anomalies)")]
    if "tenant" not in cols:
        con.execute("ALTER TABLE anomalies ADD COLUMN tenant TEXT DEFAULT 'default'")
    con.execute(
        """CREATE TABLE IF NOT EXISTS clips (
               id               INTEGER PRIMARY KEY AUTOINCREMENT,
               clip_id          TEXT,
               anomaly_id       INTEGER,
               tenant           TEXT,
               device_model     TEXT,
               reason           TEXT,
               captured_at_ms   INTEGER,
               redaction        TEXT,
               keyframes_count  INTEGER,
               storage_dir      TEXT,
               triage_json      TEXT,
               received_at      TEXT
           )"""
    )
    con.commit()
    con.close()


def _now_iso():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def store(packet, tenant):
    """Persist one packet to SQLite + the JSONL lake. Returns the new row id."""
    dets = packet.get("detections") or []
    received = _now_iso()
    con = sqlite3.connect(DB_PATH)
    cur = con.execute(
        """INSERT INTO anomalies
           (ts_ms, device_model, speed_kmh, latitude, longitude,
            accuracy_m, detections, n_detections, received_at, tenant)
           VALUES (?,?,?,?,?,?,?,?,?,?)""",
        (
            packet.get("timestampMs"),
            packet.get("deviceModel"),
            packet.get("speedKmh"),
            packet.get("latitude"),
            packet.get("longitude"),
            packet.get("accuracyM"),
            json.dumps(dets),
            len(dets),
            received,
            tenant,
        ),
    )
    con.commit()
    row_id = cur.lastrowid
    con.close()
    with open(LAKE_PATH, "a", encoding="utf-8") as f:
        f.write(json.dumps({**packet, "_received_at": received, "_tenant": tenant}) + "\n")
    return row_id


def store_clip(payload, tenant):
    """Persist redacted clip keyframes + accompanying AnomalyPacket, tenant-scoped.

    Returns a dict with clip row id, anomaly row id, stored keyframe count, and
    optional triage output. Raises ValueError on invalid or unredacted payloads.
    """
    redaction = payload.get("redaction")
    if not isinstance(redaction, str) or not redaction.strip():
        raise ValueError("redaction declaration is required (unredacted clips are refused)")

    packet = payload.get("packet")
    if not isinstance(packet, dict):
        raise ValueError("packet must be a JSON object")

    keyframes = payload.get("keyframes")
    if not isinstance(keyframes, list) or not keyframes:
        raise ValueError("keyframes must be a non-empty list")
    if len(keyframes) > MAX_KEYFRAMES_PER_CLIP:
        raise ValueError(f"too many keyframes (max {MAX_KEYFRAMES_PER_CLIP})")

    safe_tenant = _sanitize_name(tenant, "tenant")
    raw_clip_id = payload.get("clipId") or f"{packet.get('timestampMs') or 0}-{secrets.token_hex(4)}"
    safe_clip_id = _sanitize_name(raw_clip_id, "clipId")
    reason = str(payload.get("reason") or "")
    captured_at_ms = payload.get("capturedAtEpochMs", packet.get("timestampMs"))

    decoded_frames = []
    for idx, kf in enumerate(keyframes):
        if not isinstance(kf, dict):
            raise ValueError(f"keyframe[{idx}] must be an object")
        fname = _sanitize_name(kf.get("file") or f"frame_{idx:04d}.jpg", "keyframe.file")
        if not fname.lower().endswith((".jpg", ".jpeg")):
            raise ValueError(f"keyframe file must be .jpg/.jpeg: {fname!r}")
        b64 = kf.get("jpegBase64")
        if not isinstance(b64, str) or not b64.strip():
            raise ValueError(f"keyframe[{idx}] missing jpegBase64")
        try:
            raw_bytes = base64.b64decode(b64, validate=True)
        except Exception as e:
            raise ValueError(f"keyframe[{idx}] invalid base64: {e}") from e
        if not raw_bytes:
            raise ValueError(f"keyframe[{idx}] decoded empty")
        decoded_frames.append({
            "file": fname,
            "tMs": kf.get("tMs"),
            "masksApplied": kf.get("masksApplied"),
            "bytes": raw_bytes,
        })

    clip_dir = os.path.join(_clips_dir(), safe_tenant, safe_clip_id)
    os.makedirs(clip_dir, exist_ok=True)
    saved_meta_frames = []
    for f in decoded_frames:
        dst = os.path.join(clip_dir, f["file"])
        with open(dst, "wb") as out:
            out.write(f["bytes"])
        saved_meta_frames.append({
            "file": f["file"],
            "tMs": f["tMs"],
            "masksApplied": f["masksApplied"],
            "bytes": len(f["bytes"]),
        })

    anomaly_id = store(packet, safe_tenant)

    triage_result = None
    if TRIAGE_HOOK is not None:
        triage_result = TRIAGE_HOOK(packet, [f["bytes"] for f in decoded_frames], reason)

    received = _now_iso()
    meta_record = {
        "clipId": safe_clip_id,
        "anomalyId": anomaly_id,
        "tenant": safe_tenant,
        "reason": reason,
        "capturedAtEpochMs": captured_at_ms,
        "redaction": redaction.strip(),
        "packet": packet,
        "keyframes": saved_meta_frames,
        "triage": triage_result,
        "received_at": received,
    }
    with open(os.path.join(clip_dir, "clip_meta.json"), "w", encoding="utf-8") as mf:
        json.dump(meta_record, mf, indent=2)

    con = sqlite3.connect(DB_PATH)
    cur = con.execute(
        """INSERT INTO clips
           (clip_id, anomaly_id, tenant, device_model, reason, captured_at_ms,
            redaction, keyframes_count, storage_dir, triage_json, received_at)
           VALUES (?,?,?,?,?,?,?,?,?,?,?)""",
        (
            safe_clip_id,
            anomaly_id,
            safe_tenant,
            packet.get("deviceModel"),
            reason,
            captured_at_ms,
            redaction.strip(),
            len(decoded_frames),
            clip_dir,
            json.dumps(triage_result) if triage_result is not None else None,
            received,
        ),
    )
    con.commit()
    clip_row_id = cur.lastrowid
    con.close()

    with open(_clips_lake_path(), "a", encoding="utf-8") as lf:
        lf.write(json.dumps({
            **packet,
            "_clip_id": safe_clip_id,
            "_anomaly_id": anomaly_id,
            "_tenant": safe_tenant,
            "_received_at": received,
            "_redaction": redaction.strip(),
            "_keyframes": saved_meta_frames,
            "_triage": triage_result,
        }) + "\n")

    return {
        "id": clip_row_id,
        "anomalyId": anomaly_id,
        "clipId": safe_clip_id,
        "tenant": safe_tenant,
        "keyframesStored": len(decoded_frames),
        "triage": triage_result,
    }


def fetch_clips(tenant, review_status=None, limit=100):
    """Query ingested clips visible to `tenant` ('*' = all)."""
    q = "SELECT * FROM clips WHERE 1=1"
    params = []
    if tenant != "*":
        q += " AND tenant = ?"
        params.append(tenant)
    try:
        lim = int(limit)
    except (TypeError, ValueError):
        lim = 100
    q += " ORDER BY id DESC LIMIT ?"
    params.append(max(1, min(lim, 1000)))
    con = sqlite3.connect(DB_PATH)
    con.row_factory = sqlite3.Row
    rows = con.execute(q, params).fetchall()
    con.close()
    result = []
    for r in rows:
        item = dict(r)
        triage = json.loads(item["triage_json"]) if item.get("triage_json") else None
        item["triage"] = triage
        if review_status and (not triage or triage.get("review_status") != review_status):
            continue
        result.append(item)
    return result


def load_latest_model_manifest():
    """Load `<MODELS_DIR>/manifest.json` for `GET /models/latest`, or None if absent."""
    mdir = _models_dir()
    mpath = os.path.join(mdir, "manifest.json")
    if not os.path.isfile(mpath):
        return None
    with open(mpath, "r", encoding="utf-8") as f:
        manifest = json.load(f)
    if not isinstance(manifest, dict):
        raise ValueError("manifest.json must be a JSON object")

    out = dict(manifest)
    # Fill optional sidecars if omitted in manifest.json.
    if "labels" not in out:
        labels_path = os.path.join(mdir, "labels.txt")
        if os.path.isfile(labels_path):
            with open(labels_path, "r", encoding="utf-8") as lf:
                out["labels"] = [ln.strip() for ln in lf if ln.strip()]
    if "thresholds" not in out:
        thr_path = os.path.join(mdir, "thresholds.json")
        if os.path.isfile(thr_path):
            with open(thr_path, "r", encoding="utf-8") as tf:
                out["thresholds"] = json.load(tf)
    if not out.get("sha256") and isinstance(out.get("downloadUrl"), str):
        prefix = "/models/files/"
        if out["downloadUrl"].startswith(prefix):
            rel = out["downloadUrl"][len(prefix):]
            local_file = resolve_model_file(rel)
            if local_file and os.path.isfile(local_file):
                out["sha256"] = _sha256_file(local_file)
    return out


def resolve_model_file(relpath):
    """Safely resolve a file inside `<MODELS_DIR>`, blocking any path traversal."""
    mdir = os.path.realpath(_models_dir())
    decoded = unquote(relpath).lstrip("/")
    if not decoded or "\\" in decoded:
        return None
    parts = [p for p in decoded.split("/") if p]
    if any(p in (".", "..") for p in parts):
        return None
    candidate = os.path.realpath(os.path.join(mdir, *parts))
    if candidate != mdir and not candidate.startswith(mdir + os.sep):
        return None
    if not os.path.isfile(candidate):
        return None
    return candidate


def fetch(tenant, device=None, label=None, limit=100):
    """Query rows visible to `tenant` ("*" = all), with optional filters."""
    q = "SELECT * FROM anomalies WHERE 1=1"
    params = []
    if tenant != "*":
        q += " AND tenant = ?"
        params.append(tenant)
    if device:
        q += " AND device_model LIKE ?"
        params.append(f"%{device}%")
    if label:
        q += " AND detections LIKE ?"
        params.append(f'%"label": "{label}%')
    # `limit` arrives straight off the query string, so a non-numeric value must
    # not raise here: an uncaught exception in the handler thread drops the
    # connection with no response at all. Fall back to the default instead.
    try:
        lim = int(limit)
    except (TypeError, ValueError):
        lim = 100
    q += " ORDER BY id DESC LIMIT ?"
    params.append(max(1, min(lim, 1000)))
    con = sqlite3.connect(DB_PATH)
    con.row_factory = sqlite3.Row
    rows = con.execute(q, params).fetchall()
    con.close()
    return [dict(r) for r in rows]


def stats(tenant):
    where, params = ("", [])
    if tenant != "*":
        where, params = " WHERE tenant = ?", [tenant]
    con = sqlite3.connect(DB_PATH)
    total = con.execute(f"SELECT COUNT(*) FROM anomalies{where}", params).fetchone()[0]
    devices = con.execute(
        f"SELECT COUNT(DISTINCT device_model) FROM anomalies{where}", params
    ).fetchone()[0]
    dets = con.execute(
        f"SELECT COALESCE(SUM(n_detections), 0) FROM anomalies{where}", params
    ).fetchone()[0]
    con.close()
    return {"anomalies": total, "devices": devices, "detections": dets}


# ── Dashboard (server-rendered, self-contained) ──────────────────────────────

def render_dashboard(tenant, key, device=None, label=None):
    s = stats(tenant)
    rows = fetch(tenant, device=device, label=label, limit=50)

    def td(x):
        return f"<td>{html.escape('' if x is None else str(x))}</td>"

    body_rows = []
    for r in rows:
        dets = json.loads(r["detections"] or "[]")
        labels = ", ".join(
            f"{d['label']} {round(d.get('confidence', 0) * 100)}%" for d in dets
        ) or "—"
        if r["latitude"] is not None and r["longitude"] is not None:
            loc = (
                f'<a href="https://maps.google.com/?q={r["latitude"]},{r["longitude"]}" '
                f'target="_blank">{r["latitude"]:.5f}, {r["longitude"]:.5f}</a>'
                f' <span class="dim">±{int(r["accuracy_m"] or 0)}m</span>'
            )
        else:
            loc = '<span class="dim">—</span>'
        speed = "—" if r["speed_kmh"] is None else f'{r["speed_kmh"]} km/h'
        body_rows.append(
            f"<tr>{td(r['id'])}{td(r['tenant'])}<td>{loc}</td>"
            f"<td>{html.escape(speed)}</td><td>{html.escape(labels)}</td>"
            f"{td(r['device_model'])}{td(r['received_at'])}</tr>"
        )

    tenant_chip = "ALL TENANTS (admin)" if tenant == "*" else f"TENANT: {tenant}"
    esc_key = html.escape(key)
    return f"""<!doctype html>
<html><head><meta charset="utf-8"><title>ADAS Ingestion — B2B</title>
<meta http-equiv="refresh" content="5">
<style>
  :root {{ color-scheme: dark; }}
  body {{ margin:0; font-family:ui-monospace,Menlo,Consolas,monospace;
          background:#0A0A0F; color:#B0BEC5; }}
  header {{ padding:20px 24px; border-bottom:1px solid #1c2530;
            display:flex; justify-content:space-between; align-items:center; }}
  h1 {{ margin:0; font-size:18px; letter-spacing:2px; color:#00E5FF; }}
  .sub {{ color:#546E7A; font-size:12px; margin-top:4px; }}
  .chip {{ background:#12121A; border:1px solid #00E5FF44; color:#00E5FF;
           border-radius:99px; padding:6px 14px; font-size:11px; letter-spacing:1px; }}
  .stats {{ display:flex; gap:16px; padding:20px 24px; flex-wrap:wrap; }}
  .card {{ background:#12121A; border:1px solid #1c2530; border-radius:12px;
           padding:16px 20px; min-width:120px; }}
  .card .n {{ font-size:28px; font-weight:bold; color:#ECEFF1; }}
  .card .l {{ font-size:10px; letter-spacing:1px; color:#546E7A; }}
  form {{ padding:0 24px 8px; display:flex; gap:8px; flex-wrap:wrap; }}
  input {{ background:#12121A; border:1px solid #1c2530; color:#ECEFF1;
           border-radius:8px; padding:8px 12px; font:inherit; font-size:12px; }}
  button {{ background:#00E5FF22; border:1px solid #00E5FF66; color:#00E5FF;
            border-radius:8px; padding:8px 16px; font:inherit; font-size:12px;
            letter-spacing:1px; cursor:pointer; }}
  table {{ width:100%; border-collapse:collapse; font-size:12px; }}
  th,td {{ text-align:left; padding:8px 24px; border-bottom:1px solid #14181f; }}
  th {{ color:#546E7A; font-size:10px; letter-spacing:1px; text-transform:uppercase; }}
  a {{ color:#69F0AE; text-decoration:none; }}
  .dim {{ color:#546E7A; }}
  .empty {{ padding:40px 24px; color:#546E7A; }}
</style></head><body>
<header>
  <div>
    <h1>🛰️ ADAS INGESTION</h1>
    <div class="sub">model-agnostic anomaly data lake · auto-refresh 5s</div>
  </div>
  <div class="chip">{html.escape(tenant_chip)}</div>
</header>
<div class="stats">
  <div class="card"><div class="n">{s['anomalies']}</div><div class="l">ANOMALIES</div></div>
  <div class="card"><div class="n">{s['detections']}</div><div class="l">DETECTIONS</div></div>
  <div class="card"><div class="n">{s['devices']}</div><div class="l">DEVICES</div></div>
</div>
<form method="get" action="/">
  <input type="hidden" name="key" value="{esc_key}">
  <input name="device" placeholder="filter: device model" value="{html.escape(device or '')}">
  <input name="label" placeholder="filter: detection label" value="{html.escape(label or '')}">
  <button>FILTER</button>
</form>
{'<div class="empty">No matching packets. POST to <code>/ingest</code> with your X-API-Key.</div>' if not rows else
 '<table><thead><tr><th>#</th><th>Tenant</th><th>Location</th><th>Speed</th>'
 '<th>Detections</th><th>Device</th><th>Received</th></tr></thead><tbody>' +
 ''.join(body_rows) + '</tbody></table>'}
</body></html>"""


# ── HTTP ─────────────────────────────────────────────────────────────────────

class Handler(BaseHTTPRequestHandler):
    server_version = "AdasIngest/0.2"

    def _send(self, code, body, content_type="application/json"):
        payload = body.encode("utf-8") if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def _auth(self, qs):
        """Resolve tenant from X-API-Key header or ?key= param. None = unauthorized."""
        key = self.headers.get("X-API-Key") or (qs.get("key") or [None])[0]
        if key and key in API_KEYS:
            return API_KEYS[key], key
        return None, None

    def do_GET(self):
        url = urlparse(self.path)
        qs = parse_qs(url.query)
        if url.path == "/health":  # unauthenticated liveness probe
            self._send(200, json.dumps({"status": "ok"}))
            return
        tenant, key = self._auth(qs)
        if tenant is None:
            self._send(401, json.dumps({"error": "missing or invalid API key "
                                                 "(X-API-Key header or ?key=)"}))
            return
        if url.path in ("/", "/dashboard"):
            device = (qs.get("device") or [None])[0]
            label = (qs.get("label") or [None])[0]
            self._send(200, render_dashboard(tenant, key, device, label),
                       "text/html; charset=utf-8")
        elif url.path == "/anomalies":
            device = (qs.get("device") or [None])[0]
            label = (qs.get("label") or [None])[0]
            limit = (qs.get("limit") or ["200"])[0]
            self._send(200, json.dumps(fetch(tenant, device, label, limit), indent=2))
        elif url.path == "/stats":
            self._send(200, json.dumps(stats(tenant)))
        elif url.path == "/clips":
            review_status = (qs.get("review_status") or [None])[0]
            limit = (qs.get("limit") or ["100"])[0]
            self._send(200, json.dumps(fetch_clips(tenant, review_status, limit), indent=2))
        elif url.path == "/models/latest":
            try:
                manifest = load_latest_model_manifest()
            except Exception as e:
                self._send(500, json.dumps({"error": f"invalid model manifest: {e}"}))
                return
            if manifest is None:
                self._send(404, json.dumps({"error": "no active model manifest"}))
                return
            self._send(200, json.dumps(manifest, indent=2))
        elif url.path.startswith("/models/files/"):
            rel = url.path[len("/models/files/"):]
            fpath = resolve_model_file(rel)
            if fpath is None:
                self._send(404, json.dumps({"error": "model file not found"}))
                return
            ctype = "application/octet-stream"
            if fpath.endswith(".json"):
                ctype = "application/json"
            elif fpath.endswith(".txt"):
                ctype = "text/plain; charset=utf-8"
            with open(fpath, "rb") as mf:
                self._send(200, mf.read(), ctype)
        else:
            self._send(404, json.dumps({"error": "not found"}))

    def do_POST(self):
        url = urlparse(self.path)
        if url.path not in ("/ingest", "/ingest/clip"):
            self._send(404, json.dumps({"error": "not found"}))
            return
        tenant, _ = self._auth(parse_qs(url.query))
        if tenant is None:
            self._send(401, json.dumps({"error": "missing or invalid API key"}))
            return
        if tenant == "*":
            tenant = "default"  # admin key ingests into the default tenant
        try:
            n = int(self.headers.get("Content-Length", 0))
        except ValueError:
            self._send(400, json.dumps({"error": "invalid Content-Length"}))
            return
        if url.path == "/ingest/clip" and n > MAX_CLIP_BODY_BYTES:
            self._send(413, json.dumps({"error": "clip payload too large"}))
            return
        raw = self.rfile.read(n).decode("utf-8", "replace")
        try:
            payload = json.loads(raw)
            if not isinstance(payload, dict):
                raise ValueError("packet must be a JSON object")
        except Exception as e:
            self._send(400, json.dumps({"error": f"bad packet: {e}"}))
            return
        if url.path == "/ingest/clip":
            try:
                res = store_clip(payload, tenant)
            except ValueError as e:
                self._send(400, json.dumps({"error": f"bad clip: {e}"}))
                return
            print(
                f"[{_now_iso()}] ingested clip #{res['id']} ({res['clipId']}) "
                f"tenant={tenant} keyframes={res['keyframesStored']}",
                flush=True,
            )
            self._send(200, json.dumps({"status": "ok", **res}))
            return
        row_id = store(payload, tenant)
        print(
            f"[{_now_iso()}] ingested #{row_id} tenant={tenant} "
            f"device={payload.get('deviceModel')} "
            f"loc=({payload.get('latitude')},{payload.get('longitude')}) "
            f"speed={payload.get('speedKmh')} "
            f"detections={len(payload.get('detections') or [])}",
            flush=True,
        )
        self._send(200, json.dumps({"status": "ok", "id": row_id, "tenant": tenant}))

    def log_message(self, *args):
        pass  # quiet default access log; we print ingests ourselves


def main():
    global TRIAGE_HOOK
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8000)
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument(
        "--no-triage",
        action="store_true",
        help="Disable automatic Jev triage even when TYPESAFE_API_KEY is set",
    )
    args = ap.parse_args()
    load_keys()
    init_db()
    if not args.no_triage and os.environ.get("TYPESAFE_API_KEY", "").strip():
        TRIAGE_HOOK = build_jev_triage_hook()
        triage_status = "Jev enabled"
    else:
        triage_status = "disabled"
    srv = ThreadingHTTPServer((args.host, args.port), Handler)
    tenants = ", ".join(sorted(set(API_KEYS.values())))
    print(
        f"ADAS ingestion service on http://{args.host}:{args.port}  "
        f"(POST /ingest /ingest/clip · GET /anomalies /clips /stats /models/latest · "
        f"GET / dashboard · GET /health) tenants: {tenants} · triage: {triage_status}",
        flush=True,
    )
    srv.serve_forever()


if __name__ == "__main__":
    main()
