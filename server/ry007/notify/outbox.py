"""Очередь исходящих уведомлений (таблица notification_outbox).

Приём сигналов только кладёт строки (`enqueue_*`, в той же транзакции) и от Telegram не зависит. Отправка — `flush`:
строка забирается (`sending`), уходит через `Sender`, затем `sent`; сбой возвращает её в `pending` с задержкой, после
`MAX_ATTEMPTS` попыток — `dead` (видно в health.flags). Дважды одно уведомление не уходит, пока процесс не упал между
отправкой и пометкой «отправлено»: так упавшая отправка повторится (RY007-ASSUMPTION: лучше дубль, чем потеря).

Правила: каждый красный флажок уходит родителям сразу (решение владельца 10.12.2026, ADR-013; прежнее копление в сводку ADR-003
больше не применяется, код сводки остаётся только для строк `held`, созданных раньше); флажок высокой серьёзности помечен «СРОЧНО».
tamper_attempt — сразу, обычным сообщением."""
from __future__ import annotations

import json
import sqlite3
import uuid
from dataclasses import dataclass
from datetime import timedelta
from typing import Protocol

from .. import clock, health
from ..db import Database
from . import texts

MAX_ATTEMPTS = 8
CLAIM_TIMEOUT = timedelta(minutes=5)   # «забрано, но не отмечено» дольше этого — считаем, что процесс упал
BACKOFF_BASE_SECONDS = 60
BACKOFF_MAX_SECONDS = 3600


class Sender(Protocol):
    async def send(self, chat_id: int, text: str, *, button: tuple[str, str] | None = None) -> None: ...


@dataclass
class FlushResult:
    sent: int = 0
    failed: int = 0
    dead: int = 0
    digests_made: int = 0


def _insert(con: sqlite3.Connection, *, family_id: str, parent_id: str, kind: str, status: str, dedup_key: str,
            payload: dict, now: str) -> bool:
    cur = con.execute(
        "INSERT OR IGNORE INTO notification_outbox(id, family_id, parent_id, kind, status, dedup_key, payload_json, "
        "next_attempt_at, created_at) VALUES(?,?,?,?,?,?,?,?,?)",
        (str(uuid.uuid4()), family_id, parent_id, kind, status, dedup_key, json.dumps(payload, sort_keys=True), now, now))
    return cur.rowcount == 1


def _parents(con: sqlite3.Connection, family_id: str) -> list[str]:
    return [r["id"] for r in con.execute("SELECT id FROM parent WHERE family_id=? ORDER BY created_at, id", (family_id,))]


def enqueue_red_flag(con: sqlite3.Connection, *, family_id: str, device_id: str, red_flag_id: str, topic: str) -> int:
    """Всем родителям семьи, сразу (kind `red_flag_urgent` значит «без копления», а не «высокая серьёзность»; пометку «СРОЧНО»
    ставит текст по серьёзности). Возвращает число созданных строк."""
    now = clock.iso(clock.now())
    n = 0
    for pid in _parents(con, family_id):
        n += _insert(con, family_id=family_id, parent_id=pid, kind="red_flag_urgent", status="pending",
                     dedup_key=f"red_flag:{red_flag_id}",
                     payload={"red_flag_id": red_flag_id, "device_id": device_id}, now=now)
    return n


def enqueue_tamper(con: sqlite3.Connection, *, family_id: str, device_id: str, signal_id: str, kind: str,
                   occurred_at: str) -> int:
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="tamper", status="pending",
                       dedup_key=f"tamper:{signal_id}",
                       payload={"device_id": device_id, "kind": kind, "occurred_at": occurred_at}, now=now)
               for pid in _parents(con, family_id))


def enqueue_code_lockout(con: sqlite3.Connection, *, family_id: str, device_id: str, signal_id: str, wrong: int,
                         occurred_at: str) -> int:
    """Подросток несколько раз подряд ввёл неверный код доступа к приложению (ADR-012): обычное сообщение, без срочности.
    Используем вид `tamper` с видом попытки `access_code_lockout`: новая таблица не нужна. Самого кода у нас нет."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="tamper", status="pending",
                       dedup_key=f"access_code_lockout:{signal_id}",
                       payload={"device_id": device_id, "kind": "access_code_lockout", "occurred_at": occurred_at, "count": wrong},
                       now=now)
               for pid in _parents(con, family_id))


def enqueue_red_flags_setup(con: sqlite3.Connection, *, family_id: str, device_id: str, missing: str,
                            a11y_notifications: bool | None, stamp: str) -> int:
    """Напоминание родителям: на телефоне не выданы доступы красным флажкам (ADR-013, изменение 14.12.2026). Вид `tamper` с видом
    `red_flags_setup` (как access_code_lockout): новая миграция не нужна. `stamp` (серверное время) делает ключ новым для каждой
    отправки; «не чаще раза в 3 суток» решает вызывающий (`redflags.remind_setup`)."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="tamper", status="pending",
                       dedup_key=f"red_flags_setup:{device_id}:{missing}:{stamp}",
                       payload={"device_id": device_id, "kind": "red_flags_setup", "occurred_at": now, "missing": missing,
                                "a11y_notifications": a11y_notifications}, now=now)
               for pid in _parents(con, family_id))


def enqueue_appeal(con: sqlite3.Connection, *, family_id: str, device_id: str, signal_id: str, measure_id: str) -> int:
    """Оспаривание меры: сразу и не срочно (обычное сообщение). Оспаривания редки, а мера, пока родитель не посмотрел, действует.
    Текст подростка в очередь не копируется: он лежит в `signal`, а в сообщение попадает при сборке."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="appeal", status="pending",
                       dedup_key=f"appeal:{signal_id}",
                       payload={"device_id": device_id, "signal_id": signal_id, "measure_id": measure_id}, now=now)
               for pid in _parents(con, family_id))


# --- сборка сообщений -------------------------------------------------------------------------------------------------
def _flag(con: sqlite3.Connection, red_flag_id: str) -> tuple[str, str, dict, str] | None:
    r = con.execute(
        "SELECT rf.*, d.label AS dlabel, t.display_name AS tname, f.timezone AS tz FROM red_flag rf "
        "JOIN device d ON d.id=rf.device_id JOIN teen t ON t.id=d.teen_id JOIN family f ON f.id=rf.family_id WHERE rf.id=?",
        (red_flag_id,)).fetchone()
    if r is None:
        return None
    return r["tname"], r["dlabel"], dict(r), r["tz"]


def _render_appeal(con: sqlite3.Connection, payload: dict) -> str:
    dev = con.execute("SELECT d.label, d.family_id, t.display_name AS tname, f.timezone AS tz FROM device d "
                      "JOIN teen t ON t.id=d.teen_id JOIN family f ON f.id=d.family_id WHERE d.id=?", (payload["device_id"],)).fetchone()
    if dev is None:
        return "Подросток оспорил меру. Подробности недоступны. Посмотреть устройства: /status"
    sig = con.execute("SELECT payload_json, received_at FROM signal WHERE id=?", (payload["signal_id"],)).fetchone()
    text = json.loads(sig["payload_json"]).get("untrusted_text", "") if sig else ""
    # мера берётся только своего устройства и семьи: идентификатор пришёл с телефона
    m = con.execute("SELECT kind, target_kind, target, reason, expires_at, status FROM measure WHERE id=? AND device_id=? AND family_id=?",
                    (payload["measure_id"], payload["device_id"], dev["family_id"])).fetchone()
    return texts.appeal(dev["tname"], dev["label"], dict(m) if m else None, text, sig["received_at"] if sig else None,
                        texts.tz_of(dev["tz"]))


def render(con: sqlite3.Connection, row: sqlite3.Row) -> tuple[int, str]:
    """(chat_id, текст) для строки очереди. Нет данных — нейтральный текст, а не молчание."""
    parent = con.execute("SELECT telegram_user_id FROM parent WHERE id=?", (row["parent_id"],)).fetchone()
    chat_id = int(parent["telegram_user_id"])
    payload = json.loads(row["payload_json"])
    kind = row["kind"]
    if kind == "red_flag_urgent":
        found = _flag(con, payload["red_flag_id"])
        if found is None:
            return chat_id, "Получен красный флажок, подробности недоступны. Посмотрите /flags."
        teen, label, flag, tz = found
        return chat_id, texts.urgent_red_flag(teen, label, flag, texts.tz_of(tz))
    if kind == "tamper":
        dev = con.execute("SELECT d.label, t.display_name AS tname, f.timezone AS tz FROM device d JOIN teen t ON t.id=d.teen_id "
                          "JOIN family f ON f.id=d.family_id WHERE d.id=?", (payload["device_id"],)).fetchone()
        if dev is None:
            return chat_id, "Зафиксирована попытка обойти контроль. Посмотрите /status."
        if payload["kind"] == "access_code_lockout":
            return chat_id, texts.access_code_lockout(dev["tname"], dev["label"], int(payload.get("count", 0)), payload["occurred_at"],
                                                      texts.tz_of(dev["tz"]))
        if payload["kind"] == "red_flags_setup":
            return chat_id, texts.red_flags_setup(dev["tname"], dev["label"], payload.get("missing", "both"), payload.get("a11y_notifications"))
        return chat_id, texts.tamper(dev["tname"], dev["label"], payload["kind"], payload["occurred_at"], texts.tz_of(dev["tz"]))
    if kind == "appeal":
        return chat_id, _render_appeal(con, payload)
    if kind == "digest":
        items: list[tuple[str, str, dict]] = []
        tz = "UTC"
        for item_id in payload["item_ids"]:
            it = con.execute("SELECT payload_json FROM notification_outbox WHERE id=?", (item_id,)).fetchone()
            found = _flag(con, json.loads(it["payload_json"])["red_flag_id"]) if it else None
            if found:
                items.append((found[0], found[1], found[2]))
                tz = found[3]
        if not items:
            return chat_id, "Накопились красные флажки, подробности недоступны. Посмотрите /flags."
        return chat_id, texts.digest(items, texts.tz_of(tz))
    raise ValueError(f"неизвестный вид уведомления: {kind}")


# --- отправка ---------------------------------------------------------------------------------------------------------
def merge_digests(con: sqlite3.Connection, window_seconds: int) -> int:
    """Собирает накопленные флажки в сводки: родитель, у которого самому старому исполнилось окно, получает одну."""
    now = clock.now()
    cut = clock.iso(now - timedelta(seconds=window_seconds))
    made = 0
    parents = con.execute("SELECT parent_id, family_id FROM notification_outbox WHERE status='held' "
                          "GROUP BY parent_id HAVING MIN(created_at)<=?", (cut,)).fetchall()
    for p in parents:
        ids = [r["id"] for r in con.execute(
            "SELECT id FROM notification_outbox WHERE parent_id=? AND status='held' ORDER BY created_at, id", (p["parent_id"],))]
        digest_id = str(uuid.uuid4())
        con.execute(
            "INSERT INTO notification_outbox(id, family_id, parent_id, kind, status, dedup_key, payload_json, next_attempt_at, "
            "created_at) VALUES(?,?,?,?,?,?,?,?,?)",
            (digest_id, p["family_id"], p["parent_id"], "digest", "pending", f"digest:{digest_id}",
             json.dumps({"item_ids": ids}), clock.iso(now), clock.iso(now)))
        con.executemany("UPDATE notification_outbox SET status='merged' WHERE id=?", [(i,) for i in ids])
        made += 1
    return made


def _reset_stale(con: sqlite3.Connection) -> None:
    cut = clock.iso(clock.now() - CLAIM_TIMEOUT)
    con.execute("UPDATE notification_outbox SET status='pending' WHERE status='sending' AND claimed_at<?", (cut,))


def _claim(con: sqlite3.Connection, limit: int) -> list[tuple[str, int, str, str]]:
    """Забирает готовые к отправке строки и собирает тексты. (id, chat_id, text, kind)."""
    now = clock.iso(clock.now())
    rows = con.execute("SELECT * FROM notification_outbox WHERE status='pending' AND next_attempt_at<=? "
                       "ORDER BY (kind='red_flag_urgent') DESC, created_at, id LIMIT ?", (now, limit)).fetchall()
    out = []
    for r in rows:
        chat_id, text = render(con, r)
        con.execute("UPDATE notification_outbox SET status='sending', claimed_at=? WHERE id=? AND status='pending'", (now, r["id"]))
        out.append((r["id"], chat_id, text, r["kind"]))
    return out


async def flush(db: Database, sender: Sender, *, digest_window_seconds: int = 1800, limit: int = 50) -> FlushResult:
    res = FlushResult()
    with db.transaction() as con:
        _reset_stale(con)
        res.digests_made = merge_digests(con, digest_window_seconds)
    with db.transaction() as con:
        batch = _claim(con, limit)
    for nid, chat_id, text, kind in batch:
        try:
            await sender.send(chat_id, text)
        except Exception as e:  # noqa: BLE001 — любой сбой транспорта: пишем только имя класса (в тексте может быть адрес с токеном)
            reason = type(e).__name__
            with db.transaction() as con:
                row = con.execute("SELECT attempts, family_id FROM notification_outbox WHERE id=?", (nid,)).fetchone()
                attempts = row["attempts"] + 1
                dead = attempts >= MAX_ATTEMPTS
                delay = min(BACKOFF_BASE_SECONDS * 2 ** (attempts - 1), BACKOFF_MAX_SECONDS)
                con.execute("UPDATE notification_outbox SET status=?, attempts=?, last_error=?, next_attempt_at=?, claimed_at=NULL "
                            "WHERE id=?", ("dead" if dead else "pending", attempts, reason,
                                           clock.iso(clock.now() + timedelta(seconds=delay)), nid))
                health.record(con, "notify", "failure", reason=f"{kind}:{reason}", family_id=row["family_id"])
            res.failed += 1
            res.dead += dead
        else:
            with db.transaction() as con:
                con.execute("UPDATE notification_outbox SET status='sent', sent_at=?, attempts=attempts+1, last_error=NULL "
                            "WHERE id=?", (clock.iso(clock.now()), nid))
                fam = con.execute("SELECT family_id FROM notification_outbox WHERE id=?", (nid,)).fetchone()["family_id"]
                health.record(con, "notify", "success", reason=kind, family_id=fam)
            res.sent += 1
    return res
