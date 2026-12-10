"""Раздел доверия в подписанной политике (ADR-009): список адресов сервера и ключ-преемник подписи. Раздел лежит внутри
подписанного envelope, поэтому объявить их может только действующий ключ. Телефон адреса и преемника запоминает, а
переключается только по правилам агента (core/ServerFailover, core/KeyRotation)."""
from __future__ import annotations

import re
from pathlib import Path

from .config import Settings
from .signing import Signer, b64u_encode, signer_from_pem

MAX_URLS = 4
_URL = re.compile(r"^https://[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?(:[0-9]{1,5})?$")
KEY_ID = re.compile(r"^[A-Za-z0-9._:-]{1,64}$")


def parse_urls(raw: str) -> tuple[list[str], str | None]:
    """(адреса, ошибка). Пусто — ([], None). Только https://хост[:порт], без пути, строчными, без повторов, не больше 4."""
    items = [x.strip().rstrip("/").lower() for x in raw.split(",") if x.strip()]
    if not items:
        return [], None
    out: list[str] = []
    for it in items:
        if not _URL.match(it):
            return [], "RY007_SERVER_URLS: нужны адреса вида https://хост[:порт] через запятую, без пути и параметров"
        if it not in out:
            out.append(it)
    if len(out) > MAX_URLS:
        return [], f"RY007_SERVER_URLS: не больше {MAX_URLS} адресов"
    return out, None


def load_next_signer(settings: Settings) -> Signer | None:
    """Ключ-преемник из файла `RY007_SIGNING_KEY_NEXT_FILE` или None. Битый ключ — исключение при старте."""
    if not settings.signing_key_next_file:
        return None
    return signer_from_pem(Path(settings.signing_key_next_file).read_bytes(), settings.signing_key_next_id)


def section(settings: Settings, current: Signer | None, nxt: Signer | None) -> dict | None:
    """Раздел `trust` для envelope или None, если объявлять нечего (или настройки негодны: «нет» лучше негодного)."""
    out: dict = {}
    urls, err = parse_urls(settings.server_urls)
    if urls and err is None:
        out["server_urls"] = urls
    if nxt is not None and KEY_ID.match(nxt.key_id) and (current is None or nxt.public_raw != current.public_raw):
        out["next_key"] = {"key_id": nxt.key_id, "public_key": b64u_encode(nxt.public_raw)}
    return out or None
