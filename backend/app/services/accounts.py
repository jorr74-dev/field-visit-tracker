"""Users, reps and enroll codes (shared by the manager API and the CLI)."""
from __future__ import annotations

import re
from typing import Any

from sqlalchemy import select
from sqlalchemy.orm import Session

from ..auth import MANAGER_ROLES, normalize_username
from ..models import EnrollCode, Rep, User
from ..security import generate_enroll_code, hash_password, sha256_hex

ENROLL_TTL_MS = 7 * 86_400_000
USERNAME_RE = re.compile(r"^[a-z0-9_.\-]{2,64}$")
REP_ID_RE = re.compile(r"^[a-z0-9_.\-]{1,64}$")
MIN_PASSWORD_LEN = 10


class AccountError(ValueError):
    pass


class Conflict(AccountError):
    pass


def validate_password(password: str) -> None:
    if not isinstance(password, str) or len(password) < MIN_PASSWORD_LEN:
        raise AccountError(f"password must be at least {MIN_PASSWORD_LEN} characters")
    if len(password) > 256:
        raise AccountError("password too long")


def create_user(db: Session, username: str, password: str, role: str, now_ms: int) -> User:
    username = normalize_username(username)
    if not USERNAME_RE.match(username):
        raise AccountError("username must be 2-64 chars of a-z 0-9 _ . -")
    if role not in MANAGER_ROLES:
        raise AccountError(f"role must be one of {MANAGER_ROLES}")
    validate_password(password)
    if db.scalar(select(User.id).where(User.username == username)) is not None:
        raise Conflict("username already exists")
    user = User(username=username, password_hash=hash_password(password), role=role, active=True,
                created_at_ms=now_ms)
    db.add(user)
    db.flush()
    return user


NOT_TRACKED_ENROLL = ("rep is not tracked (tracked=false, e.g. a manager); enable tracking for this rep "
                      "before enrolling a tablet")


def create_rep(db: Session, rep_id: str, name: str, now_ms: int, tracked: bool = True) -> Rep:
    rep_id = rep_id.strip().lower()
    if not REP_ID_RE.match(rep_id):
        raise AccountError("rep_id must be 1-64 chars of a-z 0-9 _ . -")
    name = (name or "").strip()
    if not name or len(name) > 200:
        raise AccountError("name required (<= 200 chars)")
    if db.get(Rep, rep_id) is not None:
        raise Conflict("rep already exists")
    rep = Rep(rep_id=rep_id, name=name, active=True, tracked=bool(tracked), created_at_ms=now_ms)
    db.add(rep)
    db.flush()
    return rep


def create_enroll_code(db: Session, rep_id: str, created_by: str, now_ms: int) -> tuple[str, EnrollCode]:
    """Returns (plaintext code, row). Only the SHA-256 of the code is stored."""
    rep = db.get(Rep, rep_id)
    if rep is None or not rep.active:
        raise AccountError("unknown or inactive rep_id")
    if not rep.tracked:
        raise Conflict(NOT_TRACKED_ENROLL)
    for _ in range(10):
        code = generate_enroll_code()
        h = sha256_hex(code)
        if db.scalar(select(EnrollCode.id).where(EnrollCode.code_hash == h)) is None:
            break
    row = EnrollCode(code_hash=h, code_hint=code[-2:], rep_id=rep_id, created_by=created_by, created_at_ms=now_ms,
                     expires_at_ms=now_ms + ENROLL_TTL_MS)
    db.add(row)
    db.flush()
    return code, row


def enroll_code_dict(row: EnrollCode, now_ms: int) -> dict[str, Any]:
    if row.used_at_ms is not None:
        status = "USED"
    elif row.expires_at_ms <= now_ms:
        status = "EXPIRED"
    else:
        status = "ACTIVE"
    return {"id": row.id, "code_hint": row.code_hint, "rep_id": row.rep_id, "created_by": row.created_by,
            "created_at_ms": row.created_at_ms, "expires_at_ms": row.expires_at_ms, "used_at_ms": row.used_at_ms,
            "used_by_device_id": row.used_by_device_id, "status": status}
