"""Защита от сброса (Factory Reset Protection, ADR-010): числовые ID выделенных Google-аккаунтов владельца, которые агент
(Device Owner) прописывает в политику FRP. ID — личные данные: только из окружения сервера (`RY007_FRP_ACCOUNT_IDS`), не в git,
не в логах, не в событиях. Идут внутри подписанного envelope политики, раздел `device.frp_accounts`; на версию политики не влияют."""
from __future__ import annotations

import re

from .config import Settings

MAX_ACCOUNTS = 5
_ID = re.compile(r"^[0-9]{5,30}$")


def parse(raw: str) -> tuple[list[str], str | None]:
    """(ID, ошибка). Пусто — ([], None). Числовые ID Google-аккаунтов через запятую, 5-30 цифр, до 5, без повторов.
    В тексте ошибки значений нет."""
    items = [x.strip() for x in raw.split(",") if x.strip()]
    out: list[str] = []
    for it in items:
        if not _ID.match(it):
            return [], "RY007_FRP_ACCOUNT_IDS: нужны числовые ID Google-аккаунтов (только цифры, 5-30 знаков) через запятую, не e-mail"
        if it not in out:
            out.append(it)
    if len(out) > MAX_ACCOUNTS:
        return [], f"RY007_FRP_ACCOUNT_IDS: не больше {MAX_ACCOUNTS} аккаунтов"
    return out, None


def configured(settings: Settings) -> bool:
    ids, err = parse(settings.frp_account_ids)
    return bool(ids) and err is None


def section(settings: Settings) -> dict | None:
    """Раздел `device` для envelope или None (нет настройки или она негодна: «нет» лучше негодного; пустое не стирает защиту на телефоне)."""
    ids, err = parse(settings.frp_account_ids)
    return {"frp_accounts": ids} if ids and err is None else None
