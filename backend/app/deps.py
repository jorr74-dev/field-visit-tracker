"""FastAPI dependencies: DB session, clock, device bearer auth, manager session auth + CSRF."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Iterator, Optional

from fastapi import Depends, HTTPException, Request
from sqlalchemy import select
from sqlalchemy.orm import Session

from .auth import MANAGER_ROLES
from .models import Device, User, UserSession
from .security import CSRF_HEADER, SESSION_COOKIE, csrf_token_for, hash_token, sha256_hex, tokens_equal
from .settings import Settings

SAFE_METHODS = ("GET", "HEAD", "OPTIONS")


def get_db(request: Request) -> Iterator[Session]:
    db = request.app.state.sessionmaker()
    try:
        yield db
    finally:
        db.close()


def get_settings(request: Request) -> Settings:
    return request.app.state.settings


def now_ms(request: Request) -> int:
    return int(request.app.state.settings.clock())


def client_ip(request: Request) -> str:
    """Direct peer address. With ECVT_TRUST_PROXY=1, the last X-Forwarded-For hop instead (the address
    our own reverse proxy saw; earlier hops are client-controlled and never trusted)."""
    settings: Settings = request.app.state.settings
    if settings.trust_proxy:
        xff = request.headers.get("x-forwarded-for", "")
        hops = [h.strip() for h in xff.split(",") if h.strip()]
        if hops:
            return hops[-1][:64]
    return (request.client.host if request.client else "unknown")[:64]


def _unauthorized(detail: str = "invalid or revoked device token") -> HTTPException:
    return HTTPException(status_code=401, detail=detail, headers={"WWW-Authenticate": "Bearer"})


def current_device(request: Request, db: Session = Depends(get_db)) -> Device:
    header = request.headers.get("authorization", "")
    scheme, _, token = header.partition(" ")
    token = token.strip()
    if scheme.lower() != "bearer" or not token or len(token) > 256:
        raise _unauthorized("missing bearer token")
    h = hash_token(token)
    dev = db.scalar(select(Device).where(Device.token_hash == h))
    if dev is None or not tokens_equal(dev.token_hash, h) or dev.revoked_at_ms is not None:
        raise _unauthorized()
    dev.last_seen_ms = now_ms(request)
    db.commit()
    return dev


@dataclass
class CurrentUser:
    user_id: int
    username: str
    role: str
    sid: str
    csrf_token: str


def load_session(request: Request, db: Session) -> Optional[CurrentUser]:
    settings: Settings = request.app.state.settings
    raw = request.cookies.get(SESSION_COOKIE)
    if not raw:
        return None
    sid = request.app.state.session_signer.loads(raw, settings.session_hours * 3600)
    if not sid:
        return None
    sess = db.get(UserSession, sha256_hex(sid))
    if sess is None or sess.expires_at_ms <= now_ms(request):
        return None
    user = db.get(User, sess.user_id)
    if user is None or not user.active:
        return None
    return CurrentUser(user.id, user.username, user.role, sid, csrf_token_for(settings.secret_key, sid))


def current_user(request: Request, db: Session = Depends(get_db)) -> CurrentUser:
    cu = load_session(request, db)
    if cu is None:
        raise HTTPException(status_code=401, detail="not logged in")
    if request.method.upper() not in SAFE_METHODS:
        sent = request.headers.get(CSRF_HEADER, "")
        if not sent or not tokens_equal(sent, cu.csrf_token):
            raise HTTPException(status_code=403, detail="missing or invalid CSRF token")
    return cu


def require_manager(cu: CurrentUser = Depends(current_user)) -> CurrentUser:
    if cu.role not in MANAGER_ROLES:
        raise HTTPException(status_code=403, detail="manager role required")
    return cu


def require_admin(cu: CurrentUser = Depends(require_manager)) -> CurrentUser:
    if cu.role != "admin":
        raise HTTPException(status_code=403, detail="admin role required")
    return cu
