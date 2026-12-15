"""Красные флажки этапа 2 (ADR-013): раздел политики `device.red_flags`, переключатель семьи, состояние распознавания на телефоне.

Распознаёт сам телефон (уведомления и текст в окне мессенджера); сюда приходит только флажок: тема, серьёзность, приложение,
короткий фрагмент, хеш беседы. Всё, что пришло с телефона, здесь данные (`untrusted_*`), а не команды. Раздел политики идёт внутри
подписанного envelope и на версию политики не влияет (как access_code)."""
from __future__ import annotations

import json
import sqlite3
from datetime import timedelta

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
SETUP_FIRST_DELAY = timedelta(hours=1)    # первое напоминание не раньше часа после того, как недостача замечена (телефон могут ещё настраивать)
SETUP_REPEAT = timedelta(days=3)          # повтор для того же устройства и вида недостачи не чаще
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


def _setup_missing(block: dict) -> str | None:
    n, a = block.get("notification_access") is True, block.get("accessibility") is True
    return None if n and a else "both" if not n and not a else "accessibility" if n else "notification_access"


def remind_setup(con: sqlite3.Connection, *, family_id: str, device_id: str, block: dict | None) -> str | None:
    """Вызывается при приёме device_state (уже записанного в signal). Родителям уходит напоминание, если семья включила распознавание,
    телефон его включил (`enabled`), а доступа к уведомлениям или службы специальных возможностей нет. Не раньше часа после того, как
    недостача замечена (начало текущей серии device_state с недостачей за сутки: без новой таблицы), и не чаще раза в 3 суток на
    устройство и вид недостачи. Когда всё выдано после напоминания — один раз пишем успех `setup_fixed_after_reminder`.
    Нет блока или `enabled` не true — «неизвестно», ничего не делаем. Возвращает "sent" | "fixed" | None.
    RY007-ASSUMPTION: поле `a11y_notifications` (служба сама читает уведомления) необязательное, читаем осторожно."""
    from .notify import outbox
    if not enabled(con, family_id) or not isinstance(block, dict) or block.get("enabled") is not True:
        return None
    now = clock.now()
    missing = _setup_missing(block)
    reminded = con.execute(
        "SELECT MAX(created_at) FROM notification_outbox WHERE family_id=? AND kind='tamper' AND dedup_key LIKE ?",
        (family_id, f"red_flags_setup:{device_id}:%")).fetchone()[0]
    if missing is None:
        if reminded and not con.execute(
                "SELECT 1 FROM feature_event WHERE feature='red_flags' AND reason='setup_fixed_after_reminder' AND device_id=? "
                "AND created_at>=? LIMIT 1", (device_id, reminded)).fetchone():
            health.record(con, "red_flags", "success", reason="setup_fixed_after_reminder", family_id=family_id, device_id=device_id)
            return "fixed"
        return None
    day_ago = clock.iso(now - timedelta(days=1))
    healthy = ("json_extract(payload_json,'$.red_flags.notification_access')=1 AND json_extract(payload_json,'$.red_flags.accessibility')=1")
    since = con.execute(
        f"SELECT MIN(received_at) FROM signal WHERE device_id=? AND type='device_state' AND received_at>=? AND received_at>"
        f"COALESCE((SELECT MAX(received_at) FROM signal WHERE device_id=? AND type='device_state' AND {healthy}), '') "
        f"AND json_extract(payload_json,'$.red_flags.enabled')=1", (device_id, day_ago, device_id)).fetchone()[0]
    if since is None or now - clock.parse_iso(since) < SETUP_FIRST_DELAY:
        return None
    last_same = con.execute(
        "SELECT MAX(created_at) FROM notification_outbox WHERE family_id=? AND kind='tamper' AND dedup_key LIKE ?",
        (family_id, f"red_flags_setup:{device_id}:{missing}:%")).fetchone()[0]
    if last_same and now - clock.parse_iso(last_same) < SETUP_REPEAT:
        return None
    a11y_n = block.get("a11y_notifications")
    n = outbox.enqueue_red_flags_setup(con, family_id=family_id, device_id=device_id, missing=missing,
                                       a11y_notifications=a11y_n if isinstance(a11y_n, bool) else None, stamp=clock.iso(now))
    if n:
        health.record(con, "red_flags", "success", reason=f"setup_reminder:{missing}", family_id=family_id, device_id=device_id)
        return "sent"
    return None
