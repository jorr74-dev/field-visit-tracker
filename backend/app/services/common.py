"""Shared helpers: local dates, geo maths, audit log."""
from __future__ import annotations

import math
import re
from datetime import date, datetime, timedelta, timezone
from typing import Any, Optional

from sqlalchemy.orm import Session

from ..models import AuditLog

DAY_MS = 86_400_000
DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


def local_date_of(t_ms: int, tz_offset_min: int) -> str:
    """Calendar date at device-local time (t_ms + tz offset)."""
    dt = datetime.fromtimestamp((t_ms + tz_offset_min * 60_000) / 1000.0, tz=timezone.utc)
    return dt.date().isoformat()


def parse_date(value: str) -> date:
    if not isinstance(value, str) or not DATE_RE.match(value):
        raise ValueError("date must be YYYY-MM-DD")
    return date.fromisoformat(value)


def date_range(d_from: date, d_to: date) -> list[date]:
    out = []
    d = d_from
    while d <= d_to:
        out.append(d)
        d += timedelta(days=1)
    return out


def utc_midnight_ms(d: date) -> int:
    return int(datetime(d.year, d.month, d.day, tzinfo=timezone.utc).timestamp() * 1000)


def local_midnight_ms(d: date, tz_offset_min: int) -> int:
    """Epoch ms of 00:00 local time on local date d."""
    return utc_midnight_ms(d) - tz_offset_min * 60_000


def event_window_ms(d_from: date, d_to: date) -> tuple[int, int]:
    """UTC ms window that covers local dates d_from..d_to for any tz offset (+-14h)."""
    return utc_midnight_ms(d_from) - 15 * 3_600_000, utc_midnight_ms(d_to) + DAY_MS + 15 * 3_600_000


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6_371_008.8
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(a)))


def minutes(seconds: Optional[float]) -> float:
    return round((seconds or 0) / 60.0, 1)


def audit(db: Session, username: str, action: str, target: str, detail: Optional[dict[str, Any]], now_ms: int) -> None:
    db.add(AuditLog(username=username, action=action, target=target, detail=detail, created_at_ms=now_ms))
