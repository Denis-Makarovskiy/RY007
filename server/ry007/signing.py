"""Подпись политики для телефона: Ed25519 над `prefix || байты envelope`. Префикс домена не даёт использовать подпись
политики как подпись команды и наоборот. Приватный ключ — PEM в файле (`RY007_SIGNING_KEY_FILE`) или в переменной
(`RY007_SIGNING_KEY_PEM`), вне git. Публичный ключ телефон получает отдельным эндпоинтом и сверяет с зашитым в сборку."""
from __future__ import annotations

import base64
import binascii
import hashlib
from dataclasses import dataclass
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey

from .config import Settings

POLICY_PREFIX = b"ry007/policy/v1\n"


def b64u_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64u_decode(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def generate_private_pem() -> bytes:
    return Ed25519PrivateKey.generate().private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())


@dataclass(frozen=True)
class Signer:
    key_id: str
    sk: Ed25519PrivateKey

    @property
    def public_raw(self) -> bytes:
        return self.sk.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)

    @property
    def public_pem(self) -> str:
        return self.sk.public_key().public_bytes(
            serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo).decode("ascii")

    def sign(self, envelope: bytes, prefix: bytes = POLICY_PREFIX) -> str:
        return b64u_encode(self.sk.sign(prefix + envelope))

    def public_info(self) -> dict[str, str]:
        return {"key_id": self.key_id, "algorithm": "Ed25519", "public_key": b64u_encode(self.public_raw),
                "public_key_pem": self.public_pem}


def signer_from_pem(pem: bytes, key_id: str = "") -> Signer:
    private = serialization.load_pem_private_key(pem, password=None)
    if not isinstance(private, Ed25519PrivateKey):
        raise ValueError("ключ подписи должен быть Ed25519")
    raw = private.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    return Signer(key_id=key_id or "ry007-" + hashlib.sha256(raw).hexdigest()[:8], sk=private)


def load_signer(settings: Settings) -> Signer | None:
    """Ключ из настроек или None (тогда политика и публичный ключ отвечают 503). Битый ключ — исключение при старте."""
    if settings.signing_key_pem.strip():
        return signer_from_pem(settings.signing_key_pem.encode(), settings.signing_key_id)
    if settings.signing_key_file:
        return signer_from_pem(Path(settings.signing_key_file).read_bytes(), settings.signing_key_id)
    return None


def verify(public_key_b64u: str, envelope_b64u: str, signature_b64u: str, prefix: bytes = POLICY_PREFIX) -> bool:
    """Проверка так, как её делает телефон: над prefix || декодированные байты envelope."""
    try:
        public = Ed25519PublicKey.from_public_bytes(b64u_decode(public_key_b64u))
        public.verify(b64u_decode(signature_b64u), prefix + b64u_decode(envelope_b64u))
        return True
    except (InvalidSignature, ValueError, TypeError, binascii.Error):
        return False
