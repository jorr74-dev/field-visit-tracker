"""Password hashing (stdlib scrypt, pbkdf2 fallback), device tokens, signed session cookies, CSRF."""
from __future__ import annotations

import base64
import hashlib
import hmac
import secrets
from typing import Optional

from itsdangerous import BadData, BadSignature, SignatureExpired, URLSafeTimedSerializer

SESSION_COOKIE = "ecvt_session"
CSRF_HEADER = "X-CSRF-Token"

_SCRYPT_N = 2**14
_SCRYPT_R = 8
_SCRYPT_P = 1
_PBKDF2_ITERS = 600_000


def _b64e(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode("ascii").rstrip("=")


def _b64d(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def hash_password(password: str) -> str:
    salt = secrets.token_bytes(16)
    pw = password.encode("utf-8")
    if hasattr(hashlib, "scrypt"):
        dk = hashlib.scrypt(pw, salt=salt, n=_SCRYPT_N, r=_SCRYPT_R, p=_SCRYPT_P, dklen=32, maxmem=64 * 1024 * 1024)
        return f"scrypt${_SCRYPT_N}${_SCRYPT_R}${_SCRYPT_P}${_b64e(salt)}${_b64e(dk)}"
    dk = hashlib.pbkdf2_hmac("sha256", pw, salt, _PBKDF2_ITERS, dklen=32)
    return f"pbkdf2_sha256${_PBKDF2_ITERS}${_b64e(salt)}${_b64e(dk)}"


def verify_password(password: str, stored: str) -> bool:
    try:
        parts = stored.split("$")
        pw = password.encode("utf-8")
        if parts[0] == "scrypt" and len(parts) == 6:
            n, r, p = int(parts[1]), int(parts[2]), int(parts[3])
            salt, expected = _b64d(parts[4]), _b64d(parts[5])
            dk = hashlib.scrypt(pw, salt=salt, n=n, r=r, p=p, dklen=len(expected), maxmem=64 * 1024 * 1024)
            return hmac.compare_digest(dk, expected)
        if parts[0] == "pbkdf2_sha256" and len(parts) == 4:
            iters = int(parts[1])
            salt, expected = _b64d(parts[2]), _b64d(parts[3])
            dk = hashlib.pbkdf2_hmac("sha256", pw, salt, iters, dklen=len(expected))
            return hmac.compare_digest(dk, expected)
    except (ValueError, TypeError):
        return False
    return False


_DUMMY_HASH: Optional[str] = None


def dummy_verify(password: str) -> None:
    """Spend comparable time when the user does not exist (timing equalisation)."""
    global _DUMMY_HASH
    if _DUMMY_HASH is None:
        _DUMMY_HASH = hash_password("dummy-password-for-timing")
    verify_password(password, _DUMMY_HASH)


def sha256_hex(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def generate_device_token() -> str:
    return secrets.token_urlsafe(32)


def hash_token(token: str) -> str:
    """Only this hash is stored server-side."""
    return sha256_hex(token)


def tokens_equal(a: str, b: str) -> bool:
    return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))


ENROLL_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"


def generate_enroll_code(length: int = 8) -> str:
    return "".join(secrets.choice(ENROLL_ALPHABET) for _ in range(length))


def normalize_enroll_code(code: str) -> str:
    return "".join(ch for ch in code.upper() if ch.isalnum())


def new_session_id() -> str:
    return secrets.token_urlsafe(32)


class SessionSigner:
    def __init__(self, secret_key: str) -> None:
        self._s = URLSafeTimedSerializer(secret_key, salt="ecvt-session")

    def dumps(self, sid: str) -> str:
        return self._s.dumps(sid)

    def loads(self, value: str, max_age_s: int) -> Optional[str]:
        try:
            sid = self._s.loads(value, max_age=max_age_s)
        except (BadData, BadSignature, SignatureExpired):
            return None
        return sid if isinstance(sid, str) else None


def csrf_token_for(secret_key: str, sid: str) -> str:
    """CSRF token bound to the session id (HMAC; not stored)."""
    return hmac.new(secret_key.encode("utf-8"), b"csrf:" + sid.encode("utf-8"), hashlib.sha256).hexdigest()
