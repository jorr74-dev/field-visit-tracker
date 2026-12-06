"""Manager authentication provider interface.

LocalAuthProvider checks the local `app_user` table. An order-app SSO provider can later
implement AuthProvider and be selected in create_app without touching the routers.
"""
from __future__ import annotations

from abc import ABC, abstractmethod
from typing import Optional

from sqlalchemy import select
from sqlalchemy.orm import Session

from .models import User
from .security import dummy_verify, verify_password

MANAGER_ROLES = ("manager", "admin")


class AuthProvider(ABC):
    name: str = "abstract"

    @abstractmethod
    def authenticate(self, db: Session, username: str, password: str) -> Optional[User]:
        """Return the active User on success, else None. Must not reveal which part failed."""


class LocalAuthProvider(AuthProvider):
    name = "local"

    def authenticate(self, db: Session, username: str, password: str) -> Optional[User]:
        user = db.scalar(select(User).where(User.username == username))
        if user is None or not user.active:
            dummy_verify(password)
            return None
        if not verify_password(password, user.password_hash):
            return None
        return user


def normalize_username(username: str) -> str:
    return username.strip().lower()
