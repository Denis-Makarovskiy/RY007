"""Токены: случайные 32 байта base64url; в БД только SHA-256."""
from __future__ import annotations

import base64
import hashlib
import secrets


def new_token(prefix: str = "") -> str:
    return prefix + base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode("ascii")


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()
