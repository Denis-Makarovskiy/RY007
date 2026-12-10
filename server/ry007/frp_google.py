"""Вход Google для защиты от сброса (ADR-014): родитель нажимает «Привязать аккаунт», выбирает свой аккаунт Google, и сервер сам записывает
числовой ID этого аккаунта (`sub` токена Google) в список защиты семьи. Вводить ID руками не нужно.

OpenID Connect, код авторизации с PKCE (S256), права `openid email`:

* билет: одноразовый, на 10 минут, в БД только его хеш. Секрет PKCE не хранится: он выводится из билета (`verifier_of`), а билет
  есть только в ссылке у родителя;
* первый браузер, открывший ссылку, получает cookie-метку: перехваченная ссылка в другом браузере не завершится и не сожжёт билет;
* код меняется на `id_token` запросом на ЗАШИТЫЙ адрес Google; токен проверяется: подпись RS256 по ключам Google (JWKS), `iss`, `aud`,
  `exp`, `iat`, `nonce`, `email_verified`, `sub` — только цифры. Алгоритм из белого списка, `none`/`HS256` отвергаются;
* токены Google нигде не хранятся и не пишутся; адрес почты хранится только скрытым (`и***@gmail.com`), в журналы и аудит не идёт.

RY007-ASSUMPTION (как и у Pipidaster): числовой `sub` Google совпадает со строкой, которую ждёт
`FactoryResetProtectionPolicy.setFactoryResetProtectionAccounts`. Проверяется на телефоне чтением политики обратно (frp=on).

Сеть — только `_http_post_form` и `_http_get_json` (тесты подменяют Google)."""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import re
import secrets
import sqlite3
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from datetime import timedelta
from typing import Any
from urllib.parse import urlencode

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa

from . import clock, provisioning, tokens
from .config import Settings
from .errors import ApiError

AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"
JWKS_URL = "https://www.googleapis.com/oauth2/v3/certs"
ISSUERS = frozenset({"https://accounts.google.com", "accounts.google.com"})
SCOPE = "openid email"
HTTP_TIMEOUT = 10.0
MAX_BODY_BYTES = 65_536
JWKS_TTL_SECONDS = 3600
IAT_FUTURE_SKEW = timedelta(minutes=5)
TICKET_TTL = timedelta(minutes=10)
TICKETS_PER_HOUR = 10
CALLBACK_PATH = "/v1/public/frp/google/callback"
START_PATH = "/v1/public/frp/google/start"
_SUB_RE = re.compile(r"[0-9]{5,30}")      # как ID, который родитель вводил вручную (frp._ID)
_EMAIL_RE = re.compile(r"[^@\s]{1,64}@[^@\s]{1,255}")
_B64URL_RE = re.compile(r"[A-Za-z0-9_-]+")


class GoogleError(Exception):
    """Сбой входа Google. `code` — короткая причина для аудита (без токенов, адреса и ответа Google)."""

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


@dataclass(frozen=True)
class Claims:
    sub: str
    email: str


# --- настройки ------------------------------------------------------------------------------------------------------------

def enabled(settings: Settings) -> bool:
    """Кнопка входа есть, только если заданы клиент OAuth, его секрет и https-адрес сервера."""
    return bool(settings.google_oauth_client_id and settings.google_oauth_client_secret
                and provisioning.server_url(settings).startswith("https://"))


def redirect_uri(settings: Settings) -> str:
    return provisioning.server_url(settings) + CALLBACK_PATH


def start_url(settings: Settings, ticket: str) -> str:
    return provisioning.server_url(settings) + START_PATH + "?" + urlencode({"ticket": ticket})


def mask_email(email: str) -> str:
    """Почта «ivan» в домене gmail.com -> `i***@gmail.com`: первая буква и домен."""
    local, sep, domain = (email or "").partition("@")
    if not sep or not local or not domain:
        return "***"
    return f"{local[0]}***@{domain}"


# --- PKCE и адрес входа ---------------------------------------------------------------------------------------------------

def verifier_of(ticket: str) -> str:
    """Секрет PKCE из билета (43 знака base64url, RFC 7636). В БД его нет: там только хеш билета."""
    return base64.urlsafe_b64encode(hashlib.sha256(("ry007-frp-pkce:" + ticket).encode("utf-8")).digest()).rstrip(b"=").decode("ascii")


def challenge_of(verifier: str) -> str:
    return base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).rstrip(b"=").decode("ascii")


def authorization_url(*, client_id: str, redirect_uri: str, state: str, nonce: str, verifier: str) -> str:
    query = urlencode({
        "response_type": "code", "client_id": client_id, "redirect_uri": redirect_uri, "scope": SCOPE, "state": state, "nonce": nonce,
        "code_challenge": challenge_of(verifier), "code_challenge_method": "S256", "prompt": "select_account",
        "access_type": "online", "include_granted_scopes": "false",
    })
    return f"{AUTH_URL}?{query}"


# --- билеты ---------------------------------------------------------------------------------------------------------------

def create_ticket(con: sqlite3.Connection, *, family_id: str, parent_id: str) -> tuple[str, str]:
    """Одноразовый билет на 10 минут: (билет, expires_at). Не больше 10 билетов в час на родителя."""
    now = clock.now()
    recent = con.execute("SELECT COUNT(*) FROM frp_google_ticket WHERE parent_id=? AND created_at>?",
                         (parent_id, clock.iso(now - timedelta(hours=1)))).fetchone()[0]
    if recent >= TICKETS_PER_HOUR:
        raise ApiError(429, "rate_limited", "Слишком много попыток входа. Подождите немного.", headers={"Retry-After": "600"})
    con.execute("DELETE FROM frp_google_ticket WHERE expires_at<?", (clock.iso(now - timedelta(days=1)),))   # уборка старых
    ticket = tokens.new_token()
    expires = now + TICKET_TTL
    con.execute("INSERT INTO frp_google_ticket(id_hash, family_id, parent_id, nonce, created_at, expires_at) VALUES(?,?,?,?,?,?)",
                (tokens.hash_token(ticket), family_id, parent_id, secrets.token_urlsafe(24), clock.iso(now), clock.iso(expires)))
    return ticket, clock.iso(expires)


def _live(con: sqlite3.Connection, ticket: str) -> sqlite3.Row | None:
    if not ticket or len(ticket) > 128:
        return None
    row = con.execute("SELECT * FROM frp_google_ticket WHERE id_hash=?", (tokens.hash_token(ticket),)).fetchone()
    if row is None or row["used_at"] is not None or row["expires_at"] <= clock.iso(clock.now()):
        return None
    # родитель всё ещё в этой семье
    if con.execute("SELECT 1 FROM parent WHERE id=? AND family_id=?", (row["parent_id"], row["family_id"])).fetchone() is None:
        return None
    return row


def open_ticket(con: sqlite3.Connection, ticket: str, browser: str | None) -> tuple[sqlite3.Row, str | None] | None:
    """Страница start. Первый браузер привязывается (новая метка для cookie), следующие должны принести ту же метку.
    Неверный, чужой, использованный, просроченный билет и чужой браузер неотличимы: None."""
    row = _live(con, ticket)
    if row is None:
        return None
    if row["browser_hash"] is None:
        mark = secrets.token_urlsafe(24)
        changed = con.execute("UPDATE frp_google_ticket SET browser_hash=? WHERE id_hash=? AND browser_hash IS NULL AND used_at IS NULL",
                              (tokens.hash_token(mark), row["id_hash"])).rowcount
        return (row, mark) if changed == 1 else None
    if browser and hmac.compare_digest(tokens.hash_token(browser), row["browser_hash"]):
        return row, None
    return None


def consume_ticket(con: sqlite3.Connection, ticket: str, browser: str | None) -> sqlite3.Row | None:
    """Страница callback: гасит билет (один раз; гонку решает условный UPDATE). Без совпавшей метки браузера билет не гасится."""
    row = _live(con, ticket)
    if row is None or row["browser_hash"] is None or not browser or not hmac.compare_digest(tokens.hash_token(browser), row["browser_hash"]):
        return None
    changed = con.execute("UPDATE frp_google_ticket SET used_at=? WHERE id_hash=? AND used_at IS NULL",
                          (clock.iso(clock.now()), row["id_hash"])).rowcount
    return row if changed == 1 else None


# --- сеть (единственное место) --------------------------------------------------------------------------------------------

class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):  # noqa: ANN002, ANN003, ANN201
        return None


_OPENER = urllib.request.build_opener(_NoRedirect)


def _send(req: urllib.request.Request) -> dict[str, Any]:
    try:
        with _OPENER.open(req, timeout=HTTP_TIMEOUT) as resp:
            if resp.status != 200:
                raise GoogleError("bad_response")
            body = resp.read(MAX_BODY_BYTES + 1)
    except GoogleError:
        raise
    except (urllib.error.URLError, OSError, ValueError):
        raise GoogleError("network") from None
    if len(body) > MAX_BODY_BYTES:
        raise GoogleError("bad_response")
    try:
        data = json.loads(body)
    except ValueError:
        raise GoogleError("bad_response") from None
    if not isinstance(data, dict):
        raise GoogleError("bad_response")
    return data


def _http_post_form(url: str, data: dict[str, str]) -> dict[str, Any]:
    if url != TOKEN_URL:
        raise GoogleError("bad_host")
    return _send(urllib.request.Request(url, data=urlencode(data).encode("ascii"), method="POST",
                                        headers={"Accept": "application/json", "Content-Type": "application/x-www-form-urlencoded"}))


def _http_get_json(url: str) -> dict[str, Any]:
    if url != JWKS_URL:
        raise GoogleError("bad_host")
    return _send(urllib.request.Request(url, headers={"Accept": "application/json"}))


_jwks_cache: tuple[float, dict[str, Any]] | None = None


def reset_cache() -> None:
    global _jwks_cache
    _jwks_cache = None


def _jwks(*, refresh: bool = False) -> dict[str, Any]:
    global _jwks_cache
    now = time.monotonic()
    if not refresh and _jwks_cache is not None and now - _jwks_cache[0] < JWKS_TTL_SECONDS:
        return _jwks_cache[1]
    data = _http_get_json(JWKS_URL)
    if not isinstance(data.get("keys"), list):
        raise GoogleError("bad_jwks")
    _jwks_cache = (now, data)
    return data


def exchange_code(*, code: str, verifier: str, client_id: str, client_secret: str, redirect_uri: str) -> str:
    """Код авторизации -> `id_token`. Остальное (access_token и др.) сразу отбрасывается."""
    if not code or len(code) > 2048:
        raise GoogleError("bad_code")
    data = _http_post_form(TOKEN_URL, {
        "grant_type": "authorization_code", "code": code, "client_id": client_id, "client_secret": client_secret,
        "redirect_uri": redirect_uri, "code_verifier": verifier,
    })
    token = data.get("id_token")
    if not isinstance(token, str) or not token or len(token) > 16_384:
        raise GoogleError("no_id_token")
    return token


# --- проверка токена ------------------------------------------------------------------------------------------------------

def _b64d(part: str) -> bytes:
    if not _B64URL_RE.fullmatch(part):
        raise GoogleError("bad_token")
    return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))


def _json_part(part: str) -> dict[str, Any]:
    try:
        value = json.loads(_b64d(part))
    except (ValueError, UnicodeDecodeError):
        raise GoogleError("bad_token") from None
    if not isinstance(value, dict):
        raise GoogleError("bad_token")
    return value


def _public_key(jwk: dict[str, Any]) -> rsa.RSAPublicKey:
    try:
        n = int.from_bytes(_b64d(str(jwk["n"])), "big")
        e = int.from_bytes(_b64d(str(jwk["e"])), "big")
        return rsa.RSAPublicNumbers(e, n).public_key()
    except (KeyError, ValueError, TypeError):
        raise GoogleError("bad_jwks") from None


def _find_key(kid: str, *, refresh: bool) -> rsa.RSAPublicKey | None:
    for jwk in _jwks(refresh=refresh)["keys"]:
        if isinstance(jwk, dict) and jwk.get("kid") == kid and jwk.get("kty") == "RSA":
            return _public_key(jwk)
    return None


def verify_id_token(token: str, *, client_id: str, nonce: str) -> Claims:
    """Проверяет подпись и поля токена. Любая неудача — `GoogleError` с кратким кодом (без значений из токена)."""
    parts = token.split(".")
    if len(parts) != 3:
        raise GoogleError("bad_token")
    header = _json_part(parts[0])
    if header.get("alg") != "RS256":
        raise GoogleError("bad_alg")
    kid = header.get("kid")
    if not isinstance(kid, str) or not kid:
        raise GoogleError("bad_kid")
    key = _find_key(kid, refresh=False) or _find_key(kid, refresh=True)   # ключи Google ротируются: один повторный запрос
    if key is None:
        raise GoogleError("unknown_kid")
    try:
        key.verify(_b64d(parts[2]), f"{parts[0]}.{parts[1]}".encode("ascii"), padding.PKCS1v15(), hashes.SHA256())
    except InvalidSignature:
        raise GoogleError("bad_signature") from None
    claims = _json_part(parts[1])
    now = clock.now()
    if claims.get("iss") not in ISSUERS:
        raise GoogleError("bad_iss")
    aud = claims.get("aud")
    if isinstance(aud, list):
        if client_id not in aud or (len(aud) > 1 and claims.get("azp") != client_id):
            raise GoogleError("bad_aud")
    elif aud != client_id:
        raise GoogleError("bad_aud")
    exp, iat = claims.get("exp"), claims.get("iat")
    if isinstance(exp, bool) or not isinstance(exp, (int, float)) or now.timestamp() >= exp:
        raise GoogleError("expired")
    if iat is not None and (isinstance(iat, bool) or not isinstance(iat, (int, float)) or iat > (now + IAT_FUTURE_SKEW).timestamp()):
        raise GoogleError("bad_iat")
    got_nonce = claims.get("nonce")
    if not isinstance(got_nonce, str) or not nonce or not hmac.compare_digest(got_nonce.encode("utf-8"), nonce.encode("utf-8")):
        raise GoogleError("bad_nonce")
    if claims.get("email_verified") not in (True, "true"):
        raise GoogleError("email_not_verified")
    sub, email = claims.get("sub"), claims.get("email")
    if not isinstance(sub, str) or not _SUB_RE.fullmatch(sub):
        raise GoogleError("bad_sub")
    if not isinstance(email, str) or not _EMAIL_RE.fullmatch(email) or len(email) > 254:
        raise GoogleError("bad_email")
    return Claims(sub=sub, email=email.strip().lower())


def complete(*, code: str, verifier: str, nonce: str, client_id: str, client_secret: str, redirect_uri: str) -> Claims:
    token = exchange_code(code=code, verifier=verifier, client_id=client_id, client_secret=client_secret, redirect_uri=redirect_uri)
    return verify_id_token(token, client_id=client_id, nonce=nonce)
