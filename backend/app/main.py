"""App factory. `uvicorn app.main:app` uses the lazily-built module-level app (settings from env)."""
from __future__ import annotations

import logging
import threading
from pathlib import Path
from typing import Any, Optional

from fastapi import FastAPI
from fastapi.staticfiles import StaticFiles

from . import __version__
from .auth import AuthProvider, LocalAuthProvider
from .db import init_db, make_engine, make_sessionmaker
from .orders import make_orders_source
from .routers import auth as auth_router
from .routers import device as device_router
from .routers import manager as manager_router
from .security import SessionSigner
from .settings import Settings

STATIC_DIR = Path(__file__).resolve().parent / "static"

# Same sources as the dashboard's <meta> CSP (app/static/index.html), plus frame-ancestors, which a
# meta policy cannot express.
CONTENT_SECURITY_POLICY = (
    "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
    "img-src 'self' data: blob: https://tile.openstreetmap.org; connect-src 'self'; object-src 'none'; "
    "base-uri 'self'; form-action 'self'; frame-ancestors 'none'"
)
SECURITY_HEADERS: tuple[tuple[bytes, bytes], ...] = (
    (b"x-frame-options", b"DENY"),
    (b"content-security-policy", CONTENT_SECURITY_POLICY.encode("ascii")),
    (b"x-content-type-options", b"nosniff"),
    (b"referrer-policy", b"same-origin"),
)
CACHE_NO_STORE = (b"cache-control", b"no-store")  # API JSON carries track coordinates and personal data
HSTS = (b"strict-transport-security", b"max-age=31536000")
_MANAGED_HEADER_NAMES = {k for k, _ in SECURITY_HEADERS} | {CACHE_NO_STORE[0], HSTS[0]}

log = logging.getLogger("ecvt")


class SecurityHeadersMiddleware:
    """Pure ASGI middleware: security headers on every HTTP response, `Cache-Control: no-store` on /api/,
    and HSTS when cookies are Secure (i.e. served over HTTPS). Installed *outside* Starlette's
    ServerErrorMiddleware (see EcvtFastAPI) so unhandled-500 responses carry the headers too."""

    def __init__(self, app: Any, settings: Settings) -> None:
        self.app = app
        self.settings = settings

    async def __call__(self, scope: Any, receive: Any, send: Any) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        extra: list[tuple[bytes, bytes]] = list(SECURITY_HEADERS)
        if str(scope.get("path", "")).startswith("/api/"):
            extra.append(CACHE_NO_STORE)
        if self.settings.cookie_secure:
            extra.append(HSTS)

        async def send_with_headers(message: Any) -> None:
            if message["type"] == "http.response.start":
                headers = [(k, v) for k, v in message.get("headers", []) if k.lower() not in _MANAGED_HEADER_NAMES]
                headers.extend(extra)
                message = {**message, "headers": headers}
            await send(message)

        await self.app(scope, receive, send_with_headers)


class EcvtFastAPI(FastAPI):
    """FastAPI whose outermost layer is SecurityHeadersMiddleware. add_middleware() would place it inside
    ServerErrorMiddleware, whose 500 responses would then go out without the headers."""

    def build_middleware_stack(self) -> Any:
        return SecurityHeadersMiddleware(super().build_middleware_stack(), self.state.settings)


def warn_if_insecure_proxy_setup(settings: Settings) -> bool:
    """Production behind the shipped reverse proxy needs ECVT_TRUST_PROXY=1, otherwise every client shares the
    proxy's address and one attacker can throttle every manager's login (review H1)."""
    if settings.env.strip().lower() == "production" and not settings.trust_proxy:
        log.warning("ECVT_ENV=production with ECVT_TRUST_PROXY=0: login throttling keys on the direct peer. Behind "
                    "a reverse proxy every client then shares one address and can be throttled together. Set "
                    "ECVT_TRUST_PROXY=1 when the app port is reachable only through your proxy.")
        return True
    return False


def create_app(settings: Optional[Settings] = None, auth_provider: Optional[AuthProvider] = None) -> FastAPI:
    settings = settings or Settings.from_env()
    warn_if_insecure_proxy_setup(settings)
    engine = make_engine(settings.database_url)
    if settings.auto_create_tables:
        init_db(engine)

    app = EcvtFastAPI(title="Field Visit Tracker", version=__version__)
    app.state.settings = settings
    app.state.engine = engine
    app.state.sessionmaker = make_sessionmaker(engine)
    app.state.session_signer = SessionSigner(settings.secret_key)
    app.state.auth_provider = auth_provider or LocalAuthProvider()
    app.state.orders_source = make_orders_source(settings.orders_source)
    app.state.last_stale_sweep_ms = None  # see routers.manager.maybe_close_stale
    app.state.stale_sweep_lock = threading.Lock()

    @app.get("/healthz", tags=["health"])
    def healthz() -> dict[str, Any]:
        return {"ok": True, "version": __version__}

    app.include_router(auth_router.router)
    app.include_router(device_router.router)
    app.include_router(manager_router.router)

    # Dashboard (built by a later worker). Mounted last so API routes win.
    if (STATIC_DIR / "index.html").exists():
        app.mount("/", StaticFiles(directory=str(STATIC_DIR), html=True), name="static")
    return app


_app: Optional[FastAPI] = None


def __getattr__(name: str) -> Any:
    # Lazy so that importing create_app (tests, CLI) does not open the env database.
    global _app
    if name == "app":
        if _app is None:
            _app = create_app()
        return _app
    raise AttributeError(name)
