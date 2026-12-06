"""Engine / session factory. Works on SQLite (dev, tests) and Postgres (prod)."""
from __future__ import annotations

from sqlalchemy import Engine, create_engine, inspect, text
from sqlalchemy.orm import Session, sessionmaker

from .models import Base


def make_engine(database_url: str) -> Engine:
    kwargs: dict = {}
    if database_url.startswith("sqlite"):
        # FastAPI runs sync endpoints in a threadpool.
        kwargs["connect_args"] = {"check_same_thread": False}
    else:
        kwargs["pool_pre_ping"] = True
    return create_engine(database_url, **kwargs)


def make_sessionmaker(engine: Engine) -> sessionmaker[Session]:
    return sessionmaker(bind=engine, expire_on_commit=False)


# Columns added after the first release: (table, column, portable DDL type). create_all() does not
# alter existing tables, so add them here. Keep this list append-only.
_ADDED_COLUMNS = (
    ("visit", "auto_closed_at_ms", "BIGINT"),
    # batch 4
    ("rep", "tracked", "BOOLEAN NOT NULL DEFAULT TRUE"),
    ("visit", "source", "VARCHAR(16) NOT NULL DEFAULT 'device'"),
    ("visit", "entered_by", "VARCHAR(64)"),
    ("visit", "manual_reason", "TEXT"),
    ("visit", "voided_at_ms", "BIGINT"),
    ("visit", "voided_by", "VARCHAR(64)"),
    ("wifi_proposal", "source", "VARCHAR(24) NOT NULL DEFAULT 'CONFIRMED_VISIT'"),
    # batch 6
    ("site", "prev_rep_id", "VARCHAR(64)"),
    ("site", "reassigned_at_ms", "BIGINT"),
    # batch 8
    ("site", "owner_history", "JSON"),
    # batch 11
    ("wifi_proposal", "received_at_ms", "BIGINT"),
)


def init_db(engine: Engine) -> None:
    Base.metadata.create_all(engine)
    insp = inspect(engine)
    with engine.begin() as conn:
        for table, column, ddl_type in _ADDED_COLUMNS:
            if insp.has_table(table) and column not in {c["name"] for c in insp.get_columns(table)}:
                conn.execute(text(f"ALTER TABLE {table} ADD COLUMN {column} {ddl_type}"))
    # Data backfill (idempotent): learning records for Wi-Fi learned before site_wifi_source existed.
    from .services.wifi import backfill_wifi_sources  # local import: services depend on models, not on db

    with Session(engine) as db:
        if backfill_wifi_sources(db):
            db.commit()
