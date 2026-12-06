"""Device endpoints (contract section 3). Bearer device token except enroll."""
from __future__ import annotations

import uuid
from typing import Any, Optional

from fastapi import APIRouter, Body, Depends, HTTPException, Query
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy import select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from ..deps import current_device, get_db, get_settings, now_ms
from ..models import Device, EnrollCode, Rep, Site
from ..security import generate_device_token, hash_token, normalize_enroll_code, sha256_hex
from ..services import config as config_svc
from ..services import ingest
from ..services.sites import get_rep_sites_version, serialize_site
from ..settings import Settings

router = APIRouter(prefix="/api/v1", tags=["device"])


class EnrollIn(BaseModel):
    model_config = ConfigDict(extra="ignore")
    enroll_code: str = Field(min_length=1, max_length=32)
    device_label: str = Field(min_length=1, max_length=200)
    app_version: Optional[str] = Field(default=None, max_length=32)


@router.post("/device/enroll")
def enroll(body: EnrollIn, db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    code = normalize_enroll_code(body.enroll_code)
    row = db.scalar(select(EnrollCode).where(EnrollCode.code_hash == sha256_hex(code)))
    if row is None or row.used_at_ms is not None or row.expires_at_ms <= now:
        raise HTTPException(status_code=400, detail="invalid, used or expired enroll code")
    rep = db.get(Rep, row.rep_id)
    if rep is None or not rep.active:
        raise HTTPException(status_code=400, detail="invalid, used or expired enroll code")
    if not rep.tracked:
        raise HTTPException(status_code=409, detail="rep not tracked; this tablet cannot be enrolled for tracking")
    token = generate_device_token()
    device = Device(device_id=str(uuid.uuid4()), rep_id=rep.rep_id, label=body.device_label.strip(),
                    app_version=body.app_version, token_hash=hash_token(token), created_at_ms=now)
    db.add(device)
    row.used_at_ms = now
    row.used_by_device_id = device.device_id
    try:
        db.commit()
    except IntegrityError:
        db.rollback()
        raise HTTPException(status_code=409, detail="enrollment conflict, retry")
    return {"device_id": device.device_id, "token": token, "rep_id": rep.rep_id, "rep_name": rep.name}


@router.post("/events/batch")
def events_batch(body: Any = Body(...), device: Device = Depends(current_device), db: Session = Depends(get_db),
                 settings: Settings = Depends(get_settings), now: int = Depends(now_ms)) -> dict[str, Any]:
    try:
        result = ingest.ingest_batch(db, device, body, now, settings)
    except ingest.BatchError as e:
        db.rollback()
        raise HTTPException(status_code=e.status, detail=e.detail)
    try:
        db.commit()
    except IntegrityError:
        db.rollback()
        raise HTTPException(status_code=409, detail="concurrent write conflict; resend the batch (idempotent)")
    return result


@router.get("/sites")
def sites(since: Optional[int] = Query(default=None, ge=0), device: Device = Depends(current_device),
          db: Session = Depends(get_db)) -> dict[str, Any]:
    """Only the device's own rep territory (batch 4). `version` is per rep: it changes only when one of this
    rep's sites changes or a site is reassigned into / out of the territory."""
    version = get_rep_sites_version(db, device.rep_id)
    db.commit()  # the per-rep counter may have just been created
    if since is not None and since == version:
        return {"version": version, "sites": []}
    rows = db.scalars(select(Site).where(Site.rep_id == device.rep_id).order_by(Site.site_id)).all()
    return {"version": version, "sites": [serialize_site(s) for s in rows]}


@router.get("/config")
def device_config(device: Device = Depends(current_device), db: Session = Depends(get_db)) -> dict[str, Any]:
    out = config_svc.device_config(config_svc.get_config(db))
    rep = db.get(Rep, device.rep_id)
    # Batch 4: false for untracked reps (managers) so the app stops its tracking service itself.
    out["tracking_enabled"] = bool(rep is not None and rep.tracked and rep.active)
    return out
