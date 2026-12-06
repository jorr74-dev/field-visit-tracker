"""Login throttling with progressive delay (no indefinite lock), safe under concurrency.

Two counters per attempt:
- pair  "u:<username>|ip:<ip>": an attacker elsewhere cannot lock the real manager out of their own network;
- ip    "ip:<ip>": stops one address spraying many usernames.
After `free` failures, each further failure sets a delay of base * 2^(n - free) seconds (capped). Attempts
during the delay get 429 without checking the password. Counters reset after a quiet window.

Concurrency (review M4):
- Each attempt is **pre-charged** (counted as a failure) *before* the password check, through a
  compare-and-swap UPDATE (`WHERE failures = :read AND last_failure_ms = :read AND not_before_ms IS :read`).
  Two requests that read the same state cannot both win: the loser re-reads, sees the delay the winner set,
  and gets 429. This works on SQLite and Postgres and across processes.
- A missing row is created with INSERT ... ON CONFLICT DO NOTHING (SQLite/Postgres; savepoint + IntegrityError
  elsewhere); losing that race simply retries as an update, so simultaneous first failures never 500.
- In-process, striped locks serialise check-charge-verify for the same keys, so N parallel guesses in one
  worker are handled strictly one after another.
- A successful login refunds the IP charge and deletes the pair row.
Every recorded failure prunes rows idle for longer than the window (review L5).
"""
from __future__ import annotations

import threading
import zlib
from contextlib import contextmanager
from dataclasses import dataclass
from typing import Iterator, Optional

from sqlalchemy import and_, case, delete, insert, null, select, update
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.dialects.sqlite import insert as sqlite_insert
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from ..models import LoginThrottle
from ..settings import Settings

T = LoginThrottle.__table__
MAX_CAS_RETRIES = 8
_STRIPES = [threading.Lock() for _ in range(64)]


def pair_key(username: str, ip: str) -> str:
    return f"u:{username[:64]}|ip:{ip[:64]}"


def ip_key(ip: str) -> str:
    return f"ip:{ip[:64]}"


@contextmanager
def key_locks(keys: list[str]) -> Iterator[None]:
    """Process-local mutual exclusion per key (64 lock stripes, acquired in a fixed order: no deadlock)."""
    idx = sorted({zlib.crc32(k.encode("utf-8")) % len(_STRIPES) for k in keys})
    taken: list[int] = []
    try:
        for i in idx:
            _STRIPES[i].acquire()
            taken.append(i)
        yield
    finally:
        for i in reversed(taken):
            _STRIPES[i].release()


def delay_s(failures: int, free: int, settings: Settings) -> int:
    if failures < free:
        return 0
    return min(settings.login_delay_base_s * (2 ** min(failures - free, 20)), settings.login_delay_max_s)


@dataclass
class Charge:
    key: str
    prev_not_before_ms: Optional[int]
    new_not_before_ms: Optional[int]


def _read(db: Session, key: str) -> Optional[tuple[int, int, Optional[int]]]:
    row = db.execute(select(T.c.failures, T.c.last_failure_ms, T.c.not_before_ms).where(T.c.key == key)).first()
    return (int(row[0]), int(row[1]), row[2]) if row is not None else None


def _insert_if_absent(db: Session, key: str, failures: int, now_ms: int, not_before_ms: Optional[int]) -> bool:
    values = {"key": key, "failures": failures, "last_failure_ms": now_ms, "not_before_ms": not_before_ms}
    dialect = db.get_bind().dialect.name
    if dialect in ("sqlite", "postgresql"):
        ins = (sqlite_insert if dialect == "sqlite" else pg_insert)(T).values(**values)
        return db.execute(ins.on_conflict_do_nothing(index_elements=["key"])).rowcount == 1
    try:
        with db.begin_nested():
            db.execute(insert(T).values(**values))
        return True
    except IntegrityError:
        return False


def charge(db: Session, key: str, free: int, now_ms: int, settings: Settings) -> tuple[int, Optional[Charge]]:
    """Gate + pre-charge one attempt atomically. Returns (wait_ms, charge): wait_ms > 0 means rejected and
    nothing was charged; otherwise the attempt is admitted and already counted as a failure."""
    window_ms = settings.login_window_s * 1000
    for _ in range(MAX_CAS_RETRIES):
        cur = _read(db, key)
        if cur is None:
            d = delay_s(1, free, settings)
            nb = now_ms + d * 1000 if d else None
            if _insert_if_absent(db, key, 1, now_ms, nb):
                return 0, Charge(key, None, nb)
            continue  # a concurrent first failure inserted it: retry as an update
        n, last, nb_cur = cur
        n_eff, nb_eff = (0, None) if now_ms - last > window_ms else (n, nb_cur)
        if nb_eff is not None and nb_eff > now_ms:
            return nb_eff - now_ms, None
        new_n = n_eff + 1
        d = delay_s(new_n, free, settings)
        new_nb = now_ms + d * 1000 if d else None
        nb_match = T.c.not_before_ms.is_(None) if nb_cur is None else T.c.not_before_ms == nb_cur
        res = db.execute(
            update(T)
            .where(and_(T.c.key == key, T.c.failures == n, T.c.last_failure_ms == last, nb_match))
            .values(failures=new_n, last_failure_ms=now_ms, not_before_ms=new_nb))
        if res.rowcount == 1:
            return 0, Charge(key, nb_eff, new_nb)
    return 1000, None  # sustained contention on one key: fail closed for a second


def refund(db: Session, ch: Optional[Charge]) -> None:
    """Undo a pre-charge (successful login, or the attempt was rejected on the other key)."""
    if ch is None:
        return
    values: dict = {"failures": T.c.failures - 1}
    if ch.new_not_before_ms is not None:
        prev = ch.prev_not_before_ms if ch.prev_not_before_ms is not None else null()
        values["not_before_ms"] = case((T.c.not_before_ms == ch.new_not_before_ms, prev),
                                       else_=T.c.not_before_ms)
    db.execute(update(T).where(and_(T.c.key == ch.key, T.c.failures > 0)).values(**values))


def clear(db: Session, key: str) -> None:
    db.execute(delete(T).where(T.c.key == key))


def prune(db: Session, now_ms: int, settings: Settings) -> int:
    """Drop rows idle for longer than the window (their counters would reset anyway). Any pending delay is
    at most login_delay_max_s < login_window_s after last_failure_ms, so nothing active is lost."""
    res = db.execute(delete(T).where(T.c.last_failure_ms < now_ms - settings.login_window_s * 1000))
    return int(res.rowcount or 0)
