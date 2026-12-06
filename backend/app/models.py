"""SQLAlchemy 2.0 ORM models. Portable across SQLite and Postgres.

No sales / revenue / dollar fields anywhere (v1 rule). Tier label only.
"""
from __future__ import annotations

from typing import Any, Optional

from sqlalchemy import (
    JSON,
    BigInteger,
    Boolean,
    Float,
    ForeignKey,
    Index,
    Integer,
    String,
    Text,
    UniqueConstraint,
    true,
)
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column

NullableJSON = JSON(none_as_null=True)


class Base(DeclarativeBase):
    pass


class Rep(Base):
    __tablename__ = "rep"
    rep_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    name: Mapped[str] = mapped_column(String(200))
    active: Mapped[bool] = mapped_column(Boolean, default=True)
    # False for managers who must not be tracked: no enrolment, device events rejected, app told to stop.
    tracked: Mapped[bool] = mapped_column(Boolean, default=True, server_default=true())
    created_at_ms: Mapped[int] = mapped_column(BigInteger)


class RepSitesVersion(Base):
    """Per-rep sites version for device `GET /api/v1/sites?since=` (a rep only receives its own territory).
    Bumped only when one of the rep's sites changes or a site moves into / out of its territory."""

    __tablename__ = "rep_sites_version"
    rep_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    version: Mapped[int] = mapped_column(BigInteger)


class User(Base):
    __tablename__ = "app_user"
    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    username: Mapped[str] = mapped_column(String(64), unique=True)
    password_hash: Mapped[str] = mapped_column(String(255))
    role: Mapped[str] = mapped_column(String(16))  # manager | admin
    active: Mapped[bool] = mapped_column(Boolean, default=True)
    created_at_ms: Mapped[int] = mapped_column(BigInteger)


class UserSession(Base):
    __tablename__ = "user_session"
    sid_hash: Mapped[str] = mapped_column(String(64), primary_key=True)
    user_id: Mapped[int] = mapped_column(ForeignKey("app_user.id"), index=True)
    created_at_ms: Mapped[int] = mapped_column(BigInteger)
    expires_at_ms: Mapped[int] = mapped_column(BigInteger)


class LoginThrottle(Base):
    """Failed-login counters. key is "u:<username>|ip:<ip>" (pair) or "ip:<ip>" (per-IP, across usernames).
    Progressive delay: next attempt allowed at not_before_ms; counters reset after a quiet window."""

    __tablename__ = "login_throttle"
    key: Mapped[str] = mapped_column(String(200), primary_key=True)
    failures: Mapped[int] = mapped_column(Integer, default=0)
    last_failure_ms: Mapped[int] = mapped_column(BigInteger)
    not_before_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)


class Device(Base):
    __tablename__ = "device"
    device_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    rep_id: Mapped[str] = mapped_column(ForeignKey("rep.rep_id"), index=True)
    label: Mapped[str] = mapped_column(String(200))
    app_version: Mapped[Optional[str]] = mapped_column(String(32), nullable=True)
    token_hash: Mapped[str] = mapped_column(String(64), unique=True)
    created_at_ms: Mapped[int] = mapped_column(BigInteger)
    revoked_at_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    last_seen_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    last_heartbeat_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    last_heartbeat: Mapped[Optional[dict[str, Any]]] = mapped_column(NullableJSON, nullable=True)
    last_tz_offset_min: Mapped[Optional[int]] = mapped_column(Integer, nullable=True)


class EnrollCode(Base):
    __tablename__ = "enroll_code"
    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    code_hash: Mapped[str] = mapped_column(String(64), unique=True)
    code_hint: Mapped[str] = mapped_column(String(8))
    rep_id: Mapped[str] = mapped_column(ForeignKey("rep.rep_id"), index=True)
    created_by: Mapped[str] = mapped_column(String(64))
    created_at_ms: Mapped[int] = mapped_column(BigInteger)
    expires_at_ms: Mapped[int] = mapped_column(BigInteger)
    used_at_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    used_by_device_id: Mapped[Optional[str]] = mapped_column(String(64), nullable=True)


class Site(Base):
    __tablename__ = "site"
    site_id: Mapped[str] = mapped_column(String(128), primary_key=True)
    name: Mapped[str] = mapped_column(String(300))
    address: Mapped[Optional[str]] = mapped_column(String(300), nullable=True)
    city: Mapped[Optional[str]] = mapped_column(String(120), nullable=True)
    state: Mapped[Optional[str]] = mapped_column(String(16), nullable=True)
    zip: Mapped[Optional[str]] = mapped_column(String(16), nullable=True)
    tier: Mapped[Optional[str]] = mapped_column(String(2), nullable=True)
    rep_id: Mapped[Optional[str]] = mapped_column(String(64), nullable=True, index=True)
    lat: Mapped[float] = mapped_column(Float)
    lon: Mapped[float] = mapped_column(Float)
    entrance: Mapped[Optional[dict[str, Any]]] = mapped_column(NullableJSON, nullable=True)
    footprint: Mapped[Optional[list[Any]]] = mapped_column(NullableJSON, nullable=True)
    footprint_quality: Mapped[str] = mapped_column(String(16), default="NONE")
    footprint_source: Mapped[Optional[str]] = mapped_column(String(200), nullable=True)
    lot_radius_m: Mapped[float] = mapped_column(Float, default=120.0)
    inside_radius_m: Mapped[float] = mapped_column(Float, default=25.0)
    wifi: Mapped[list[str]] = mapped_column(JSON, default=list)
    active: Mapped[bool] = mapped_column(Boolean, default=True)
    updated_at_ms: Mapped[int] = mapped_column(BigInteger)
    # Last reassignment (batch 6): the previous rep's events from before this instant are still accepted.
    prev_rep_id: Mapped[Optional[str]] = mapped_column(String(64), nullable=True)
    reassigned_at_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    # Batch 8: last 3 previous owners, newest first: [{"rep_id": ..., "reassigned_at_ms": ...}].
    owner_history: Mapped[Optional[list[Any]]] = mapped_column(NullableJSON, nullable=True)


class AppState(Base):
    """Small key/value store: sites_version (int_value), config (json_value)."""

    __tablename__ = "app_state"
    key: Mapped[str] = mapped_column(String(64), primary_key=True)
    int_value: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    json_value: Mapped[Optional[dict[str, Any]]] = mapped_column(NullableJSON, nullable=True)


class Event(Base):
    """Raw device event, stored as received (t_ms untouched)."""

    __tablename__ = "event"
    event_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    device_id: Mapped[str] = mapped_column(String(64), index=True)
    rep_id: Mapped[str] = mapped_column(String(64), index=True)
    batch_id: Mapped[Optional[str]] = mapped_column(String(128), nullable=True)
    type: Mapped[str] = mapped_column(String(16))
    t_ms: Mapped[int] = mapped_column(BigInteger)
    tz_offset_min: Mapped[int] = mapped_column(Integer)
    visit_id: Mapped[Optional[str]] = mapped_column(String(64), nullable=True, index=True)
    site_id: Mapped[Optional[str]] = mapped_column(String(128), nullable=True)
    payload: Mapped[dict[str, Any]] = mapped_column(JSON)
    received_at_ms: Mapped[int] = mapped_column(BigInteger)

    __table_args__ = (Index("ix_event_rep_type_t", "rep_id", "type", "t_ms"),)


class Visit(Base):
    """Device-derived visit row. Rebuilt from events; never edited by managers."""

    __tablename__ = "visit"
    visit_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    device_id: Mapped[str] = mapped_column(String(64), index=True)
    rep_id: Mapped[str] = mapped_column(String(64), index=True)
    site_id: Mapped[str] = mapped_column(String(128), index=True)
    detected_site_id: Mapped[str] = mapped_column(String(128))
    rep_confirmed_site_id: Mapped[Optional[str]] = mapped_column(String(128), nullable=True)
    lot_arrive_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    lot_depart_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    inside_intervals: Mapped[list[Any]] = mapped_column(JSON, default=list)
    inside_seconds: Mapped[int] = mapped_column(Integer, default=0)
    lot_seconds: Mapped[int] = mapped_column(Integer, default=0)
    status: Mapped[str] = mapped_column(String(16))
    confidence: Mapped[Optional[float]] = mapped_column(Float, nullable=True)
    signals_used: Mapped[list[str]] = mapped_column(JSON, default=list)
    ambiguous: Mapped[bool] = mapped_column(Boolean, default=False)
    candidates: Mapped[list[Any]] = mapped_column(JSON, default=list)
    gap_seconds: Mapped[int] = mapped_column(Integer, default=0)
    gap_intervals: Mapped[list[Any]] = mapped_column(JSON, default=list)
    tz_offset_min: Mapped[int] = mapped_column(Integer, default=0)
    local_date: Mapped[str] = mapped_column(String(10), index=True)
    corrected: Mapped[bool] = mapped_column(Boolean, default=False)
    # Set by the stale-OPEN sweep (services.visits.close_stale_open). Ignored once a VISIT_CLOSED exists.
    auto_closed_at_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    # "device" (rebuilt from events) or "manual" (entered by a manager; status MANUAL; never rebuilt).
    source: Mapped[str] = mapped_column(String(16), default="device", server_default="device")
    entered_by: Mapped[Optional[str]] = mapped_column(String(64), nullable=True)
    manual_reason: Mapped[Optional[str]] = mapped_column(Text, nullable=True)
    voided_at_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)
    voided_by: Mapped[Optional[str]] = mapped_column(String(64), nullable=True)
    updated_at_ms: Mapped[int] = mapped_column(BigInteger)


class VisitCorrection(Base):
    __tablename__ = "visit_correction"
    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    visit_id: Mapped[str] = mapped_column(ForeignKey("visit.visit_id"), index=True)
    field: Mapped[str] = mapped_column(String(32))
    old_value: Mapped[Any] = mapped_column(NullableJSON, nullable=True)
    new_value: Mapped[Any] = mapped_column(NullableJSON, nullable=True)
    reason: Mapped[str] = mapped_column(Text)
    username: Mapped[str] = mapped_column(String(64))
    created_at_ms: Mapped[int] = mapped_column(BigInteger)


class WifiProposal(Base):
    __tablename__ = "wifi_proposal"
    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    site_id: Mapped[str] = mapped_column(String(128), index=True)
    visit_id: Mapped[str] = mapped_column(String(64))
    bssid: Mapped[str] = mapped_column(String(17), index=True)
    device_id: Mapped[str] = mapped_column(String(64))
    t_ms: Mapped[int] = mapped_column(BigInteger)
    # "CONFIRMED_VISIT" (default; promotes after 2 distinct visits) or "TABLET_IN_USE" (promotes at once).
    source: Mapped[str] = mapped_column(String(24), default="CONFIRMED_VISIT", server_default="CONFIRMED_VISIT")
    # Server receipt time (batch 11); NULL on older rows. Used by the rep-hotspot rule after an admin unblock.
    received_at_ms: Mapped[Optional[int]] = mapped_column(BigInteger, nullable=True)

    __table_args__ = (UniqueConstraint("site_id", "visit_id", "bssid", name="uq_wifi_prop"),)


class SiteWifiSource(Base):
    """How each BSSID in site.wifi got there: TABLET_IN_USE / CONFIRMED_VISIT (learned) or IMPORTED (site
    import, recorded from batch 6 on). BSSIDs with no row predate this table and were never backfilled."""

    __tablename__ = "site_wifi_source"
    site_id: Mapped[str] = mapped_column(String(128), primary_key=True)
    bssid: Mapped[str] = mapped_column(String(17), primary_key=True)
    source: Mapped[str] = mapped_column(String(24))
    learned_at_ms: Mapped[int] = mapped_column(BigInteger)


class WifiBlacklist(Base):
    __tablename__ = "wifi_blacklist"
    bssid: Mapped[str] = mapped_column(String(17), primary_key=True)
    reason: Mapped[str] = mapped_column(String(300))
    created_at_ms: Mapped[int] = mapped_column(BigInteger)


class WifiRepBlacklist(Base):
    """A BSSID blocked for one rep's territory only: the rep's own hotspot (car / MiFi / phone), detected when
    a TABLET_IN_USE seed is also proposed by the same rep at another site (batch 6)."""

    __tablename__ = "wifi_rep_blacklist"
    rep_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    bssid: Mapped[str] = mapped_column(String(17), primary_key=True)
    reason: Mapped[str] = mapped_column(String(300))
    created_at_ms: Mapped[int] = mapped_column(BigInteger)


class WifiRepAllow(Base):
    """Admin unblocked this (rep, BSSID) (batch 11, review r5 M-1): the rep-hotspot rule may only re-block it on
    reports received after allowed_at_ms. Removed when such fresh evidence re-blocks it."""

    __tablename__ = "wifi_rep_allow"
    rep_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    bssid: Mapped[str] = mapped_column(String(17), primary_key=True)
    allowed_at_ms: Mapped[int] = mapped_column(BigInteger)
    allowed_by: Mapped[str] = mapped_column(String(64))


class AuditLog(Base):
    __tablename__ = "audit_log"
    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    username: Mapped[str] = mapped_column(String(64))
    action: Mapped[str] = mapped_column(String(64))
    target: Mapped[str] = mapped_column(String(200), index=True)
    detail: Mapped[Optional[dict[str, Any]]] = mapped_column(NullableJSON, nullable=True)
    created_at_ms: Mapped[int] = mapped_column(BigInteger)
