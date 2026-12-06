"""Server config: work window + EngineConfig overrides (contract section 2 field list)."""
from __future__ import annotations

import math
import re
from typing import Any

from sqlalchemy.orm import Session

from ..models import AppState

CONFIG_KEY = "config"

# EngineConfig defaults in snake_case, exactly the contract table. (type, lo, hi)
ENGINE_DEFAULTS: dict[str, Any] = {
    "near_radius_m": 400,
    "stop_speed_mps": 1.5,
    "lot_arrive_dwell_s": 30,
    "inside_enter_score": 0.70,
    "inside_exit_score": 0.30,
    "inside_enter_dwell_s": 45,
    "inside_exit_dwell_s": 60,
    "score_ema_alpha": 0.35,
    "lot_depart_grace_s": 90,
    "gap_timeout_s": 300,
    "gap_close_visit_s": 2700,
    "ambiguous_margin_score": 0.15,
    "cn0_drop_db": 8.0,
    "wifi_strong_dbm": -70,
    "wifi_learn_min_dbm": -65,
    "wifi_learn_min_scans": 3,
    "wifi_learn_min_inside_s": 300,
    "track_sample_min_interval_s": 15,
    # Contract v2 (possible-inside evidence for LOT_ONLY vs UNVERIFIED)
    "possible_inside_score": 0.45,
    "possible_inside_min_s": 300,
    # Engine round-3 keys (possible-inside run length, inside latch release)
    "possible_inside_run_s": 60,
    "latch_release_min_m": 15,
    "latch_release_fixes": 3,
    # Engine v3 keys (contract section 2 table; server-overridable since batch 6)
    "latch_release_hold_s": 30,
    "latch_relatch_fixes": 3,
    "relatch_stay_s": 60,
    "tablet_use_min_s": 120,
    "gnss_baseline_min_speed_mps": 3.0,
    "seed_min_geo": 0.2,
    # Batch 8: step-count latch release
    "latch_release_steps": 10,
    "latch_release_steps_window_s": 30,
    # Orchestrator round (armed latch, parked GNSS level). The app maps 35 keys; the server offers the same 35.
    "armed_latch_after_s": 120,
    "parked_drop_db": 3.0,
    "parked_return_window_s": 90,
    "parked_return_db": 1.5,
}

ENGINE_RULES: dict[str, tuple[type, float, float]] = {
    "near_radius_m": (int, 50, 5000),
    "stop_speed_mps": (float, 0.1, 10.0),
    "lot_arrive_dwell_s": (int, 1, 3600),
    "inside_enter_score": (float, 0.0, 1.0),
    "inside_exit_score": (float, 0.0, 1.0),
    "inside_enter_dwell_s": (int, 1, 3600),
    "inside_exit_dwell_s": (int, 1, 3600),
    "score_ema_alpha": (float, 0.01, 1.0),
    "lot_depart_grace_s": (int, 1, 3600),
    "gap_timeout_s": (int, 30, 7200),
    "gap_close_visit_s": (int, 60, 86400),
    "ambiguous_margin_score": (float, 0.0, 1.0),
    "cn0_drop_db": (float, 0.5, 40.0),
    "wifi_strong_dbm": (int, -120, 0),
    "wifi_learn_min_dbm": (int, -120, 0),
    "wifi_learn_min_scans": (int, 1, 100),
    "wifi_learn_min_inside_s": (int, 0, 86400),
    "track_sample_min_interval_s": (int, 1, 3600),
    "possible_inside_score": (float, 0.2, 0.9),
    "possible_inside_min_s": (int, 60, 3600),
    "possible_inside_run_s": (int, 0, 600),
    "latch_release_min_m": (int, 5, 100),
    "latch_release_fixes": (int, 1, 20),
    "latch_release_hold_s": (int, 0, 300),
    "latch_relatch_fixes": (int, 1, 20),
    "relatch_stay_s": (int, 0, 600),
    "tablet_use_min_s": (int, 30, 1800),
    "gnss_baseline_min_speed_mps": (float, 1.0, 10.0),
    "seed_min_geo": (float, 0.0, 1.0),
    "latch_release_steps": (int, 3, 100),
    "latch_release_steps_window_s": (int, 5, 300),
    "armed_latch_after_s": (int, 30, 600),
    "parked_drop_db": (float, 2.0, 6.0),
    "parked_return_window_s": (int, 60, 180),
    "parked_return_db": (float, 1.0, 3.0),
}

DEFAULT_CONFIG: dict[str, Any] = {
    "work_days": [1, 2, 3, 4, 5, 6],
    "work_start": "07:00",
    "work_end": "19:00",
    "heartbeat_interval_s": 900,
    # Fallback device tz for reps with no events yet (Arizona, no DST). Server-side only.
    "default_tz_offset_min": -420,
    "engine_overrides": {},
}

PARKED_MIN_GAP_DB = 1.0  # parked_return_db <= parked_drop_db - 1.0 (effective values)

HHMM_RE = re.compile(r"^([01]\d|2[0-3]):([0-5]\d)$")


class ConfigError(ValueError):
    pass


def hhmm_to_min(s: str) -> int:
    m = HHMM_RE.match(s)
    if not m:
        raise ConfigError("time must be HH:MM (24h)")
    return int(m.group(1)) * 60 + int(m.group(2))


def get_config(db: Session) -> dict[str, Any]:
    row = db.get(AppState, CONFIG_KEY)
    cfg = dict(DEFAULT_CONFIG)
    cfg["engine_overrides"] = {}
    if row and row.json_value:
        for k in DEFAULT_CONFIG:
            if k in row.json_value:
                cfg[k] = row.json_value[k]
    return cfg


def effective_engine(cfg: dict[str, Any]) -> dict[str, Any]:
    eng = dict(ENGINE_DEFAULTS)
    eng.update(cfg.get("engine_overrides") or {})
    return eng


def device_config(cfg: dict[str, Any]) -> dict[str, Any]:
    """GET /api/v1/config shape (contract section 3)."""
    return {
        "work_days": cfg["work_days"],
        "work_start": cfg["work_start"],
        "work_end": cfg["work_end"],
        "heartbeat_interval_s": cfg["heartbeat_interval_s"],
        "engine": effective_engine(cfg),
    }


def manager_config(cfg: dict[str, Any]) -> dict[str, Any]:
    return {
        "work_days": cfg["work_days"],
        "work_start": cfg["work_start"],
        "work_end": cfg["work_end"],
        "heartbeat_interval_s": cfg["heartbeat_interval_s"],
        "default_tz_offset_min": cfg["default_tz_offset_min"],
        "engine_overrides": cfg["engine_overrides"],
        "engine_defaults": dict(ENGINE_DEFAULTS),
        "engine_effective": effective_engine(cfg),
    }


def _validate_engine(overrides: Any) -> dict[str, Any]:
    if not isinstance(overrides, dict):
        raise ConfigError("engine_overrides must be an object")
    out: dict[str, Any] = {}
    for k, v in overrides.items():
        if k not in ENGINE_RULES:
            raise ConfigError(f"unknown engine field: {k}")
        typ, lo, hi = ENGINE_RULES[k]
        if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v):
            raise ConfigError(f"{k} must be a number")
        if typ is int:
            if isinstance(v, float) and not v.is_integer():
                raise ConfigError(f"{k} must be an integer")
            v = int(v)
        else:
            v = float(v)
        if not (lo <= v <= hi):
            raise ConfigError(f"{k} out of range [{lo}, {hi}]")
        out[k] = v
    eff = dict(ENGINE_DEFAULTS)
    eff.update(out)
    if eff["inside_exit_score"] >= eff["inside_enter_score"]:
        raise ConfigError("inside_exit_score must be below inside_enter_score")
    if eff["gap_close_visit_s"] <= eff["gap_timeout_s"]:
        raise ConfigError("gap_close_visit_s must exceed gap_timeout_s")
    # Review r5 M-2: "indoor drop" (>= parked_drop_db below the parked level) and "back at the parked level"
    # (<= parked_return_db below it) must not overlap, or a walk inside a lightly roofed store cuts the visit.
    if eff["parked_return_db"] > eff["parked_drop_db"] - PARKED_MIN_GAP_DB + 1e-9:
        raise ConfigError(
            f"parked_return_db ({eff['parked_return_db']}) must be at least {PARKED_MIN_GAP_DB} dB below "
            f"parked_drop_db ({eff['parked_drop_db']}); values not overridden use their defaults")
    return out


def validate_and_merge(current: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
    allowed = set(DEFAULT_CONFIG)
    for k in body:
        if k not in allowed:
            raise ConfigError(f"unknown config field: {k}")
    new = dict(current)
    if "work_days" in body:
        wd = body["work_days"]
        if (not isinstance(wd, list) or not wd or len(set(wd)) != len(wd)
                or any(isinstance(d, bool) or not isinstance(d, int) or not 1 <= d <= 7 for d in wd)):
            raise ConfigError("work_days must be a non-empty list of distinct ISO weekdays 1..7")
        new["work_days"] = sorted(wd)
    for k in ("work_start", "work_end"):
        if k in body:
            if not isinstance(body[k], str):
                raise ConfigError(f"{k} must be HH:MM")
            hhmm_to_min(body[k])
            new[k] = body[k]
    # A window may cross midnight (e.g. 07:00-01:00 = until 01:00 the next morning, owned by the start day);
    # only an empty window (start == end) is invalid.
    if hhmm_to_min(new["work_start"]) == hhmm_to_min(new["work_end"]):
        raise ConfigError("work_start must differ from work_end (a window may cross midnight)")
    if "heartbeat_interval_s" in body:
        hb = body["heartbeat_interval_s"]
        if isinstance(hb, bool) or not isinstance(hb, int) or not 60 <= hb <= 3600:
            raise ConfigError("heartbeat_interval_s must be an integer 60..3600")
        new["heartbeat_interval_s"] = hb
    if "default_tz_offset_min" in body:
        tz = body["default_tz_offset_min"]
        if isinstance(tz, bool) or not isinstance(tz, int) or not -840 <= tz <= 840:
            raise ConfigError("default_tz_offset_min must be an integer -840..840")
        new["default_tz_offset_min"] = tz
    if "engine_overrides" in body:
        new["engine_overrides"] = _validate_engine(body["engine_overrides"])
    return new


def save_config(db: Session, cfg: dict[str, Any]) -> None:
    row = db.get(AppState, CONFIG_KEY)
    if row is None:
        db.add(AppState(key=CONFIG_KEY, json_value=cfg))
    else:
        row.json_value = dict(cfg)
    db.flush()
