"""Наблюдатель за тишиной (ADR-018, слабое место К4): уведомление родителям «телефон молчит» и «снова на связи»,
а также флажки здоровья для администратора в Telegram.

Время решает сервер: молчание считаем по `device.last_seen_at` (каждый запрос устройства, часы сервера). Сканирование
вызывается из цикла бота (`bot/transport.py`); если процесс бота не работает, не уходит ничего (это К3, отдельно)."""
from __future__ import annotations

import json
import sqlite3
from datetime import datetime, timedelta

from . import clock, silence
from .notify import outbox

BACK_LOOKBACK = timedelta(days=30)     # «снова на связи» ищем для пауз, о которых сообщили не раньше 30 суток назад
ADMIN_REMINDER = timedelta(hours=24)   # напоминание администратору, пока флажки не сняты


def scan_silence(con: sqlite3.Connection, *, hours: int) -> dict:
    """Один проход (в транзакции записи). `hours <= 0` — выключено. Возвращает счётчики для журнала."""
    res = {"silent": 0, "back": 0}
    if hours <= 0:
        return res
    now = clock.now()
    now_iso = clock.iso(now)
    cut = clock.iso(now - timedelta(hours=hours))
    for d in con.execute("SELECT id, family_id, last_seen_at FROM device WHERE status='active' AND last_seen_at IS NOT NULL "
                         "AND last_seen_at<=?", (cut,)).fetchall():
        res["silent"] += outbox.enqueue_device_silent(con, d["family_id"], d["id"], d["last_seen_at"])
    look = clock.iso(now - BACK_LOOKBACK)
    rows = con.execute("SELECT DISTINCT n.family_id, json_extract(n.payload_json,'$.device_id') AS device_id, "
                       "json_extract(n.payload_json,'$.since') AS since FROM notification_outbox n "
                       "WHERE n.kind='tamper' AND json_extract(n.payload_json,'$.kind')='device_silent' "
                       "AND n.status!='dead' AND n.created_at>=?", (look,)).fetchall()
    for r in rows:
        dev = con.execute("SELECT last_seen_at FROM device WHERE id=? AND family_id=? AND status='active'",
                          (r["device_id"], r["family_id"])).fetchone()
        if dev is None or dev["last_seen_at"] is None or not r["since"] or dev["last_seen_at"] <= r["since"]:
            continue
        first = con.execute("SELECT MIN(received_at) FROM signal WHERE device_id=? AND received_at>?",
                            (r["device_id"], r["since"])).fetchone()[0]
        if first:
            back_at, reason = first, None
        else:   # были только опросы политики: сигналов нет, причину по ним не вычислить
            back_at, reason = dev["last_seen_at"], "unknown"
        if now < clock.parse_iso(back_at) + silence.QUEUE_WINDOW:   # очередь жизненного цикла ещё не пришла
            continue
        if reason is None:
            reason = silence.classify(con, r["device_id"], r["since"], back_at)
        minutes = int((clock.parse_iso(back_at) - clock.parse_iso(r["since"])).total_seconds() // 60)
        res["back"] += outbox.enqueue_device_back(con, r["family_id"], r["device_id"], r["since"], back_at, minutes, reason, now_iso)
    return res


def admin_flags_decision(current: list[str], last_sent: frozenset[str] | None, last_sent_at: datetime | None,
                         now: datetime) -> str | None:
    """Текст для администратора или None. Шлём: появились флажки, которых не было в прошлой отправке; флажки сняты после
    непустой отправки; напоминание раз в 24 часа, пока список не пуст. Только коды флажков, данных детей в них нет."""
    cur = frozenset(current)
    prev = last_sent or frozenset()
    if cur:
        new = cur - prev
        due = last_sent_at is None or now - last_sent_at >= ADMIN_REMINDER
        if not new and not due:
            return None
        head = "Флажки здоровья RY007: " + ("появились новые" if new else "напоминание, не сняты")
        return head + "\n" + "\n".join(f"• {c}" for c in sorted(cur))
    if prev:
        return "Флажки здоровья RY007 сняты: флажков нет. Это не гарантия, что всё работает: смотрите health-report."
    return None
