"""Environment-driven settings.

ECVT_DATABASE_URL   default sqlite:///./ecvt.sqlite
ECVT_SECRET_KEY     signing key for session cookies. Required (>= 32 chars, not a placeholder) when
                    ECVT_COOKIE_SECURE=1 or ECVT_ENV=production; otherwise a random per-process key is used
                    with a warning (sessions die on restart).
ECVT_ENV            "development" (default) or "production"
ECVT_ORDERS_SOURCE  default "null"
ECVT_COOKIE_SECURE  "1" -> session cookie gets the Secure attribute
ECVT_SESSION_HOURS  session lifetime, default 12
ECVT_TRUST_PROXY    "1" -> take the client IP for login throttling from the last X-Forwarded-For hop
                    (only behind a reverse proxy you control that appends it); default: direct peer address
"""
from __future__ import annotations

import os
import secrets
import time
import warnings
from dataclasses import dataclass, field
from typing import Callable

MIN_SECRET_LEN = 32
# Values shipped in .env.example / docs, plus common placeholders. Compared case-insensitively.
PLACEHOLDER_SECRETS = frozenset({
    "change-me", "change-me-to-a-long-random-string", "changeme", "secret", "null", "1", "12",
    "your-secret-key", "replace-me",
})


class InsecureConfigError(ValueError):
    pass


def _truthy(v: str) -> bool:
    return v.strip().lower() in ("1", "true", "yes")


def system_now_ms() -> int:
    return int(time.time() * 1000)


@dataclass
class Settings:
    database_url: str = "sqlite:///./ecvt.sqlite"
    secret_key: str = ""
    orders_source: str = "null"
    cookie_secure: bool = False
    session_hours: int = 12
    env: str = "development"
    trust_proxy: bool = False
    # Login throttling (progressive delay, no hard lock). Pair = (username, client IP).
    login_pair_free_failures: int = 5
    login_ip_free_failures: int = 20
    login_delay_base_s: int = 15
    login_delay_max_s: int = 15 * 60
    login_window_s: int = 60 * 60  # counters reset after this long without a failure
    # Event sanity window relative to server clock.
    t_ms_max_past_days: int = 60
    t_ms_max_future_s: int = 6 * 3600
    max_batch_events: int = 500
    auto_create_tables: bool = True
    # Injectable clock (epoch ms). Tests replace it.
    clock: Callable[[], int] = field(default=system_now_ms)

    @property
    def strict(self) -> bool:
        return self.cookie_secure or self.env.strip().lower() == "production"

    def __post_init__(self) -> None:
        if self.strict:
            validate_secret(self.secret_key)
        elif not self.secret_key:
            warnings.warn(
                "ECVT_SECRET_KEY not set; using a random per-process key (sessions will not survive restart)",
                stacklevel=2,
            )
            self.secret_key = secrets.token_urlsafe(48)

    @classmethod
    def from_env(cls) -> "Settings":
        env = os.environ
        return cls(
            database_url=env.get("ECVT_DATABASE_URL", "sqlite:///./ecvt.sqlite"),
            secret_key=env.get("ECVT_SECRET_KEY", ""),
            orders_source=env.get("ECVT_ORDERS_SOURCE", "null"),
            cookie_secure=_truthy(env.get("ECVT_COOKIE_SECURE", "0")),
            session_hours=int(env.get("ECVT_SESSION_HOURS", "12")),
            env=env.get("ECVT_ENV", "development"),
            trust_proxy=_truthy(env.get("ECVT_TRUST_PROXY", "0")),
        )


def validate_secret(secret: str) -> None:
    """Refuse missing, placeholder or short keys (used when cookies are Secure or ECVT_ENV=production)."""
    s = (secret or "").strip()
    if not s:
        raise InsecureConfigError("ECVT_SECRET_KEY is required when ECVT_COOKIE_SECURE=1 or ECVT_ENV=production")
    low = s.lower()
    if low in PLACEHOLDER_SECRETS or "change-me" in low or "changeme" in low:
        raise InsecureConfigError("ECVT_SECRET_KEY is a placeholder value; generate a random key")
    if len(s) < MIN_SECRET_LEN:
        raise InsecureConfigError(f"ECVT_SECRET_KEY must be at least {MIN_SECRET_LEN} characters")
