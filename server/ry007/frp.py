"""Защита от сброса (Factory Reset Protection, ADR-010): числовые ID выделенных Google-аккаунтов владельца, которые агент
(Device Owner) прописывает в политику FRP. ID — личные данные: только из окружения сервера (`RY007_FRP_ACCOUNT_IDS`), не в git,
не в логах, не в событиях. Идут внутри подписанного envelope политики, раздел `device.frp_accounts`; на версию политики не влияют."""
from __future__ import annotations

import re
import sqlite3

from . import audit, clock, health
from .config import Settings
from .errors import ApiError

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


def family_ids(con: sqlite3.Connection, family_id: str) -> list[str]:
    """ID, заданные семьёй в Mini App, в порядке ввода."""
    return [r["account_id"] for r in con.execute(
        "SELECT account_id FROM family_frp_account WHERE family_id=? ORDER BY position", (family_id,))]


def merged(settings: Settings, family: list[str]) -> list[str]:
    """Список семьи плюс окружение сервера (запасной общий список), без повторов, не больше 5: сначала семья."""
    env_ids, err = parse(settings.frp_account_ids)
    out: list[str] = []
    for i in list(family) + (env_ids if err is None else []):   # негодное окружение игнорируем: «нет» лучше негодного
        if i not in out:
            out.append(i)
    return out[:MAX_ACCOUNTS]


def section(settings: Settings, family: list[str] | tuple[str, ...] = ()) -> dict | None:
    """Раздел `device` для envelope или None (нет настройки или она негодна: «нет» лучше негодного; пустое не стирает защиту на телефоне)."""
    ids = merged(settings, list(family))
    return {"frp_accounts": ids} if ids else None


def parse_family_input(raw: list[str]) -> list[str]:
    """Проверка ввода родителя: числовые ID, до 5, без повторов. Значения в тексте ошибки не повторяем."""
    out: list[str] = []
    for it in raw:
        it = (it or "").strip()
        if not _ID.match(it):
            raise ApiError(422, "validation_error", "Нужны числовые ID Google-аккаунтов: только цифры, от 5 до 30 знаков, не e-mail.")
        if it not in out:
            out.append(it)
    if len(out) > MAX_ACCOUNTS:
        raise ApiError(422, "validation_error", f"Не больше {MAX_ACCOUNTS} аккаунтов.")
    return out


def mask(account_id: str) -> str:
    return "…" + account_id[-4:]


def view(con: sqlite3.Connection, settings: Settings, family_id: str) -> dict:
    """Для экрана родителя: аккаунт показываем скрыто (почта «и***@gmail.com», если вход был через Google, иначе последние 4 цифры ID);
    ID окружения сервера считаем числом, не показываем."""
    from . import frp_google
    rows = con.execute("SELECT account_id, email_masked FROM family_frp_account WHERE family_id=? ORDER BY position", (family_id,)).fetchall()
    fam = [r["account_id"] for r in rows]
    env_ids, err = parse(settings.frp_account_ids)
    return {"accounts": [r["email_masked"] or mask(r["account_id"]) for r in rows], "count": len(fam), "max": MAX_ACCOUNTS,
            "google_login": frp_google.enabled(settings),
            "server_extra": len([i for i in env_ids if i not in fam]) if err is None else 0,
            "active_total": len(merged(settings, fam))}


def set_family_ids(con: sqlite3.Connection, *, family_id: str, parent_id: str, ids: list[str], request_id: str | None) -> dict:
    now = clock.iso(clock.now())
    before = len(family_ids(con, family_id))
    con.execute("DELETE FROM family_frp_account WHERE family_id=?", (family_id,))
    for pos, i in enumerate(ids):
        con.execute("INSERT INTO family_frp_account(family_id, account_id, position, created_at, created_by) VALUES(?,?,?,?,?)",
                    (family_id, i, pos, now, parent_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.frp_accounts_set",
                object_type="family", object_id=family_id, request_id=request_id,
                details={"count": len(ids), "was": before})   # сами ID в журнал не пишем
    health.record(con, "miniapp", "success", reason="frp_accounts_set", family_id=family_id)
    return {"count": len(ids)}


def clear_family_ids(con: sqlite3.Connection, *, family_id: str, parent_id: str, request_id: str | None) -> dict:
    n = con.execute("DELETE FROM family_frp_account WHERE family_id=?", (family_id,)).rowcount
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.frp_accounts_cleared",
                object_type="family", object_id=family_id, request_id=request_id, details={"was": n})
    health.record(con, "miniapp", "success", reason="frp_accounts_cleared", family_id=family_id)
    return {"count": 0}


def add_google_account(con: sqlite3.Connection, *, family_id: str, parent_id: str, account_id: str, email: str) -> str:
    """Аккаунт после входа Google (ADR-014): добавить в конец списка семьи. Возвращает added | exists | limit.
    В аудит идёт только итог и число аккаунтов: ни ID, ни почты."""
    from . import frp_google
    if not _ID.match(account_id):
        raise ValueError("bad account id")
    fam = family_ids(con, family_id)
    if account_id in fam:
        con.execute("UPDATE family_frp_account SET email_masked=? WHERE family_id=? AND account_id=?",
                    (frp_google.mask_email(email), family_id, account_id))
        result = "exists"
    elif len(fam) >= MAX_ACCOUNTS:
        result = "limit"
    else:
        pos = (con.execute("SELECT COALESCE(MAX(position), -1) FROM family_frp_account WHERE family_id=?", (family_id,)).fetchone()[0]) + 1
        con.execute("INSERT INTO family_frp_account(family_id, account_id, position, created_at, created_by, email_masked) VALUES(?,?,?,?,?,?)",
                    (family_id, account_id, pos, clock.iso(clock.now()), parent_id, frp_google.mask_email(email)))
        result = "added"
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.frp_google_linked",
                object_type="family", object_id=family_id, details={"result": result, "count": len(family_ids(con, family_id))})
    health.record(con, "miniapp", "success" if result != "limit" else "failure", reason=f"frp_google_{result}", family_id=family_id)
    return result
