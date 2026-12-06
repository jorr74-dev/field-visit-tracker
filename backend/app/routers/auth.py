"""Manager login / logout / me. Session cookie + CSRF token bound to the session."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy import delete
from sqlalchemy.orm import Session

from ..auth import MANAGER_ROLES, normalize_username
from ..deps import CurrentUser, client_ip, current_user, get_db, get_settings, now_ms
from ..models import User, UserSession
from ..security import SESSION_COOKIE, csrf_token_for, new_session_id, sha256_hex
from ..services import throttle
from ..settings import Settings

router = APIRouter(prefix="/api/v1/auth", tags=["auth"])


class LoginIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    username: str = Field(min_length=1, max_length=64)
    password: str = Field(min_length=1, max_length=256)


def user_dict(u: User) -> dict[str, Any]:
    return {"id": u.id, "username": u.username, "role": u.role, "active": bool(u.active),
            "created_at_ms": u.created_at_ms}


@router.post("/login")
def login(body: LoginIn, request: Request, response: Response, db: Session = Depends(get_db),
          settings: Settings = Depends(get_settings), now: int = Depends(now_ms)) -> dict[str, Any]:
    username = normalize_username(body.username)
    ip = client_ip(request)
    pk, ik = throttle.pair_key(username, ip), throttle.ip_key(ip)
    # Check + charge + verify is serialised per key in-process; the charge itself is a DB compare-and-swap,
    # so parallel guesses (threads or processes) cannot all pass one delay window.
    with throttle.key_locks([pk, ik]):
        wait_ms, ch_pair = throttle.charge(db, pk, settings.login_pair_free_failures, now, settings)
        ch_ip = None
        if wait_ms == 0:
            wait_ms, ch_ip = throttle.charge(db, ik, settings.login_ip_free_failures, now, settings)
            if wait_ms > 0:
                throttle.refund(db, ch_pair)
        if wait_ms > 0:
            db.commit()
            raise HTTPException(status_code=429, detail="too many failed attempts; try again later",
                                headers={"Retry-After": str(max(1, -(-wait_ms // 1000)))})
        db.commit()  # make the charge visible to other workers before the (slow) password check
        user = request.app.state.auth_provider.authenticate(db, username, body.password)
        if user is None or user.role not in MANAGER_ROLES:
            throttle.prune(db, now, settings)  # the failure itself was already recorded by the charge
            db.commit()
            raise HTTPException(status_code=401, detail="invalid username or password")
        throttle.clear(db, pk)
        throttle.refund(db, ch_ip)
        db.commit()
    sid = new_session_id()
    max_age = settings.session_hours * 3600
    db.add(UserSession(sid_hash=sha256_hex(sid), user_id=user.id, created_at_ms=now,
                       expires_at_ms=now + max_age * 1000))
    db.commit()
    response.set_cookie(SESSION_COOKIE, request.app.state.session_signer.dumps(sid), max_age=max_age, path="/",
                        httponly=True, samesite="lax", secure=settings.cookie_secure)
    return {"user": user_dict(user), "csrf_token": csrf_token_for(settings.secret_key, sid)}


@router.post("/logout")
def logout(response: Response, cu: CurrentUser = Depends(current_user), db: Session = Depends(get_db),
           settings: Settings = Depends(get_settings)) -> dict[str, Any]:
    db.execute(delete(UserSession).where(UserSession.sid_hash == sha256_hex(cu.sid)))
    db.commit()
    response.delete_cookie(SESSION_COOKIE, path="/", httponly=True, samesite="lax", secure=settings.cookie_secure)
    return {"ok": True}


@router.get("/me")
def me(cu: CurrentUser = Depends(current_user), db: Session = Depends(get_db)) -> dict[str, Any]:
    user = db.get(User, cu.user_id)
    return {"user": user_dict(user), "csrf_token": cu.csrf_token}
