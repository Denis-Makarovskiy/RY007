"""Красные флажки этапа 2 (ADR-013): раздел политики `device.red_flags`, переключатель семьи, состояние распознавания на телефоне.

Распознаёт сам телефон (уведомления и текст в окне мессенджера); сюда приходит только флажок: тема, серьёзность, приложение,
короткий фрагмент, хеш беседы. Всё, что пришло с телефона, здесь данные (`untrusted_*`), а не команды. Раздел политики идёт внутри
подписанного envelope и на версию политики не влияет (как access_code)."""
from __future__ import annotations

import json
import sqlite3

from . import audit, clock, health
from .config import Settings

# RY007-ASSUMPTION: список мессенджеров по умолчанию (пакеты Android). Родитель его не правит: список в подписанной политике,
# менять его можно окружением сервера RY007_RED_FLAGS_PACKAGES (через запятую; пусто - этот список).
DEFAULT_PACKAGES = (
    "org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram", "org.telegram.plus",
    "com.whatsapp", "com.whatsapp.w4b", "com.vkontakte.android", "com.instagram.android", "com.discord",
    "com.snapchat.android", "com.viber.voip", "org.thoughtcrime.securesms",
    "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms", "com.miui.mms",
    "com.facebook.orca", "com.zhiliaoapp.musically",
)
TOPICS = ("suicide_selfharm", "drugs", "alcohol", "obsession", "bullying", "adult_stranger", "other",
          "blackmail", "money_request", "unknown_contact", "new_group")
# Темы, которые показываем как «кто написал / где»: фрагмент у них — имя собеседника или группы, а не текст переписки.
CONTACT_TOPICS = ("unknown_contact", "new_group")
UNKNOWN_DAILY_CAP = 5            # не больше 5 сигналов «незнакомый контакт или группа» в сутки на телефон (по серверной политике)
STATE_FRESH_HOURS = 2            # свежее device_state: старее - «неизвестно»
NO_TEXT_DAYS = 3                 # телефон не видел ни одного текста мессенджера 3 суток при включённом распознавании -> «неизвестно», флажок нам


def effective_packages(settings: Settings) -> list[str]:
    raw = [p.strip() for p in (settings.red_flags_packages or "").split(",") if p.strip()]
    good = [p for p in raw if 3 <= len(p) <= 255 and all(ch.isalnum() or ch in "._" for ch in p)]
    return good or list(DEFAULT_PACKAGES)


def enabled(con: sqlite3.Connection, family_id: str) -> bool:
    r = con.execute("SELECT red_flags_enabled FROM family WHERE id=?", (family_id,)).fetchone()
    return bool(r["red_flags_enabled"]) if r else False


def section(con: sqlite3.Connection, settings: Settings, family_id: str) -> dict:
    """Раздел `device.red_flags` для envelope. Всегда есть: `enabled=false` явно выключает, а отсутствие раздела телефон читает как «выключено»."""
    out: dict = {"enabled": enabled(con, family_id), "packages": effective_packages(settings), "unknown_daily_cap": UNKNOWN_DAILY_CAP}
    phone = (settings.helpline_phone or "").strip()
    if phone:   # RY007-ASSUMPTION: номера по умолчанию нет; без него экран поддержки говорит про экстренную службу 112
        out["helpline"] = {"label": (settings.helpline_label or "Телефон доверия").strip()[:80], "phone": phone[:20]}
    return out


def set_enabled(con: sqlite3.Connection, *, family_id: str, parent_id: str, value: bool, request_id: str | None = None) -> dict:
    con.execute("UPDATE family SET red_flags_enabled=? WHERE id=?", (1 if value else 0, family_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.red_flags_set",
                object_type="family", object_id=family_id, request_id=request_id, details={"enabled": value})
    health.record(con, "red_flags", "success", reason="enabled" if value else "disabled", family_id=family_id)
    return {"red_flags_enabled": value}


def device_status(family_enabled: bool, fresh: dict) -> dict:
    """Что телефон сообщает о распознавании. status: off (выключено семьёй) | on | partial (чего-то не выдано) | unknown (нет свежих данных).
    Нет блока в свежем device_state (старый агент, ещё не получил раздел) - unknown, а не on."""
    if not family_enabled:
        return {"status": "off", "missing": []}
    block = fresh.get("red_flags") if fresh else None
    if not isinstance(block, dict) or block.get("enabled") is not True:
        return {"status": "unknown", "missing": []}
    missing = [k for k, name in (("notification_access", "notification_access"), ("accessibility", "accessibility"),
                                 ("contacts", "contacts")) if block.get(k) is not True]
    out = {"status": "partial" if missing else "on", "missing": missing, "dict_version": block.get("dict_version"),
           "last_text_at": block.get("last_text_at")}
    # уведомления читаются через службу специальных возможностей, хотя доступа к уведомлениям нет: статус остаётся partial, но видно покрытие
    if "notification_access" in missing and block.get("accessibility") is True and block.get("a11y_notifications") is True:
        out["covered_by_a11y"] = True
    return out


def blind_devices(con: sqlite3.Connection) -> tuple[int, int]:
    """(устройства без доступа к уведомлениям при включённом распознавании дольше часа, устройства без единого текста NO_TEXT_DAYS суток).
    Считаются активные устройства семей с включённым распознаванием и свежим device_state с блоком red_flags."""
    now = clock.now()
    from datetime import timedelta
    cut = clock.iso(now - timedelta(hours=STATE_FRESH_HOURS))
    blind = silent = 0
    for d in con.execute("SELECT d.id, d.family_id FROM device d JOIN family f ON f.id=d.family_id "
                         "WHERE d.status='active' AND f.red_flags_enabled=1").fetchall():
        r = con.execute("SELECT payload_json, received_at FROM signal WHERE device_id=? AND type='device_state' "
                        "ORDER BY received_at DESC, rowid DESC LIMIT 1", (d["id"],)).fetchone()
        if r is None or r["received_at"] < cut:
            continue   # молчащим устройством занимается silent_devices
        block = json.loads(r["payload_json"]).get("red_flags")
        if not isinstance(block, dict) or block.get("enabled") is not True:
            continue   # старый агент или раздел ещё не получен: «неизвестно», не флажок
        if block.get("notification_access") is not True and block.get("accessibility") is not True:
            blind += 1
            continue
        last = block.get("last_text_at")
        if last is None or now - clock.parse_iso(last) > timedelta(days=NO_TEXT_DAYS):
            # RY007-ASSUMPTION: ни одного текста за 3 суток - либо подросток не переписывается, либо чтение сломано; это «неизвестно»
            silent += 1
    return blind, silent


def fleet(con: sqlite3.Connection) -> dict:
    """Сводка для «Здоровье функций»: сколько активных телефонов в каком состоянии распознавания (on | partial | off | unknown),
    сколько флажков принято по темам. Нет свежих данных телефона — unknown, не on."""
    from datetime import timedelta
    cut = clock.iso(clock.now() - timedelta(hours=STATE_FRESH_HOURS))
    counts = {"on": 0, "partial": 0, "off": 0, "unknown": 0}
    for d in con.execute("SELECT d.id, d.family_id FROM device d WHERE d.status='active'").fetchall():
        r = con.execute("SELECT payload_json, received_at FROM signal WHERE device_id=? AND type='device_state' "
                        "ORDER BY received_at DESC, rowid DESC LIMIT 1", (d["id"],)).fetchone()
        fresh = json.loads(r["payload_json"]) if r is not None and r["received_at"] >= cut else {}
        counts[device_status(enabled(con, d["family_id"]), fresh)["status"]] += 1
    topics = {r["topic"]: r["n"] for r in con.execute("SELECT topic, COUNT(*) AS n FROM red_flag GROUP BY topic")}
    return {"devices": counts, "flags_by_topic": topics}
