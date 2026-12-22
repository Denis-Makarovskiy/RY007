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
from typing import Protocol, Sequence

from .. import clock, health, outcomes
from ..db import Database
from . import texts

MAX_ATTEMPTS = 8
CLAIM_TIMEOUT = timedelta(minutes=5)   # «забрано, но не отмечено» дольше этого — считаем, что процесс упал
BACKOFF_BASE_SECONDS = 60
BACKOFF_MAX_SECONDS = 3600


@dataclass(frozen=True)
class Button:
    """Инлайн-кнопка: либо `callback_data` (до 64 байт), либо `web_app_url` (Mini App)."""
    text: str
    callback_data: str | None = None
    web_app_url: str | None = None


Keyboard = Sequence[Sequence[Button]]


class Sender(Protocol):
    async def send(self, chat_id: int, text: str, *, button: tuple[str, str] | None = None,
                   buttons: Keyboard | None = None) -> None: ...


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


def enqueue_device_silent(con: sqlite3.Connection, family_id: str, device_id: str, since: str) -> int:
    """Телефон молчит дольше порога (ADR-018, К4). Вид `tamper` с видом `device_silent`: новая миграция не нужна. Ключ несёт `since`
    (последний выход на связь): одно уведомление на одну паузу."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="tamper", status="pending",
                       dedup_key=f"device_silent:{device_id}:{since}",
                       payload={"device_id": device_id, "kind": "device_silent", "occurred_at": since, "since": since}, now=now)
               for pid in _parents(con, family_id))


def enqueue_device_back(con: sqlite3.Connection, family_id: str, device_id: str, since: str, back_at: str, minutes: int,
                        reason: str, now: str) -> int:
    """Телефон снова на связи после уведомления «молчит» (ADR-018). Одно на паузу."""
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="tamper", status="pending",
                       dedup_key=f"device_back:{device_id}:{since}",
                       payload={"device_id": device_id, "kind": "device_back", "occurred_at": back_at, "since": since,
                                "back_at": back_at, "minutes": minutes, "reason": reason}, now=now)
               for pid in _parents(con, family_id))


def enqueue_measures_report(con: sqlite3.Connection, *, family_id: str, device_id: str, day: str) -> int:
    """Утренний итог по мерам (ADR-022). Вид `tamper` с видом `measures_report` (не обход контроля): новая миграция не нужна.
    Отчёт считается при отправке. Один на устройство, дату и родителя."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="tamper", status="pending",
                       dedup_key=f"measures_report:{device_id}:{day}",
                       payload={"device_id": device_id, "kind": "measures_report", "date": day, "occurred_at": now}, now=now)
               for pid in _parents(con, family_id))


def _render_measures_report(con: sqlite3.Connection, payload: dict) -> str:
    """Сбой расчёта не должен останавливать всю очередь: нейтральный текст и запись в здоровье."""
    family_id = None
    try:
        dev = con.execute("SELECT d.label, d.family_id, t.display_name AS tname FROM device d JOIN teen t ON t.id=d.teen_id "
                          "WHERE d.id=?", (payload["device_id"],)).fetchone()
        family_id = dev["family_id"]
        rep = outcomes.report(con, family_id, payload["device_id"], payload["date"])
        return texts.measures_report_text(rep, dev["tname"], dev["label"])
    except Exception as e:  # noqa: BLE001
        health.record(con, "measures", "failure", reason=f"render:{type(e).__name__}", family_id=family_id)
        return "Итог по мерам за прошедшие сутки собрать не получилось: сработали ли меры, неизвестно. Посмотреть позже: /effect"


def enqueue_appeal(con: sqlite3.Connection, *, family_id: str, device_id: str, signal_id: str, measure_id: str) -> int:
    """Оспаривание меры: сразу и не срочно (обычное сообщение). Оспаривания редки, а мера, пока родитель не посмотрел, действует.
    Текст подростка в очередь не копируется: он лежит в `signal`, а в сообщение попадает при сборке."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="appeal", status="pending",
                       dedup_key=f"appeal:{signal_id}",
                       payload={"device_id": device_id, "signal_id": signal_id, "measure_id": measure_id}, now=now)
               for pid in _parents(con, family_id))


def enqueue_advice(con: sqlite3.Connection, *, family_id: str, advice_id: str) -> int:
    """Карточка предложения ИИ каждому родителю семьи (ADR-016). Текст собирается при отправке, в очереди только id."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="advice", status="pending", dedup_key=f"advice:{advice_id}",
                       payload={"advice_id": advice_id}, now=now)
               for pid in _parents(con, family_id))


def enqueue_goal_done(con: sqlite3.Connection, *, family_id: str, device_id: str, goal_id: str, day: str) -> int:
    """«Цель дня выполнена» (ADR-019): одно сообщение на устройство и сутки, сколько бы раз сервер ни пересчитал. Возвращает число новых строк."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="goal_done", status="pending",
                       dedup_key=f"goal_done:{device_id}:{day}", payload={"device_id": device_id, "goal_id": goal_id, "day": day}, now=now)
               for pid in _parents(con, family_id))


def enqueue_goal_claim(con: sqlite3.Connection, *, family_id: str, claim_id: str) -> int:
    """«Просит засчитать пункт» с кнопками «Засчитать» / «Нет» (ADR-019). Текст собирается при отправке, в очереди только id заявки."""
    now = clock.iso(clock.now())
    return sum(_insert(con, family_id=family_id, parent_id=pid, kind="goal_claim", status="pending", dedup_key=f"goal_claim:{claim_id}",
                       payload={"claim_id": claim_id}, now=now)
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


def webapp_link(base: str, advice_id: str) -> str:
    return f"{base}{'&' if '?' in base else '?'}advice={advice_id}"


def _render_advice(con: sqlite3.Connection, payload: dict, miniapp_url: str) -> tuple[str, list[list[Button]]]:
    a = con.execute("SELECT a.*, d.label AS dlabel, t.display_name AS tname, f.timezone AS tz FROM advice a "
                    "JOIN device d ON d.id=a.device_id JOIN teen t ON t.id=d.teen_id JOIN family f ON f.id=a.family_id WHERE a.id=?",
                    (payload["advice_id"],)).fetchone()
    if a is None:
        return "Помощник прислал предложение, подробности недоступны.", []
    tz = texts.tz_of(a["tz"])
    adv = {"kind": a["kind"], "target_kind": a["target_kind"], "target": a["target"], "params": json.loads(a["params_json"]),
           "duration_minutes": a["duration_minutes"], "reason": a["reason"], "principle_text": a["principle_text"],
           "skipped_soft": bool(a["skipped_soft"]), "status": a["status"], "situation": a["situation"], "why": a["why"],
           "consequences": a["consequences"]}
    lines: list[str] = []
    for e in json.loads(a["evidence_json"]):
        if e["type"] == "red_flag":
            f = con.execute("SELECT * FROM red_flag WHERE id=? AND family_id=?", (e["id"], a["family_id"])).fetchone()
            if f:
                lines.append(f"• флажок: {texts.TOPIC_RU.get(f['topic'], f['topic'])}, серьёзность {texts.SEVERITY_RU.get(f['severity'], f['severity'])}, "
                             f"{texts.fmt_time(f['phone_occurred_at'], tz)}, приложение {texts.quote(f['untrusted_app'], 60)}, "
                             f"{texts.quote(f['untrusted_fragment'], 160)}")
        else:
            sg = con.execute("SELECT type, phone_occurred_at, payload_json FROM signal WHERE id=? AND family_id=?",
                             (e["id"], a["family_id"])).fetchone()
            if sg:
                pl = json.loads(sg["payload_json"])
                quoted = ", ".join(f"{k[len('untrusted_'):]}: {texts.quote(str(v), 80)}" for k, v in sorted(pl.items())
                                   if k.startswith("untrusted_") and isinstance(v, (str, int, float)))
                lines.append(f"• сигнал {sg['type']}, {texts.fmt_time(sg['phone_occurred_at'], tz)}" + (f", {quoted}" if quoted else ""))
    text = texts.advice_card(teen=a["tname"], device_label=a["dlabel"], adv=adv, evidence_lines=lines, tz=tz)
    if a["status"] != "pending":
        return text, []
    row2 = [Button("Другая мера", web_app_url=webapp_link(miniapp_url, a["id"]))] if miniapp_url else []
    return text, [[Button("Да", callback_data=f"adv:y:{a['id']}"), Button("Нет", callback_data=f"adv:n:{a['id']}")]] + ([row2] if row2 else [])


def _goal_row(con: sqlite3.Connection, device_id: str) -> sqlite3.Row | None:
    return con.execute("SELECT d.label, t.display_name AS tname, f.timezone AS tz FROM device d JOIN teen t ON t.id=d.teen_id "
                       "JOIN family f ON f.id=d.family_id WHERE d.id=?", (device_id,)).fetchone()


def _render_goal_done(con: sqlite3.Connection, payload: dict) -> str:
    dev = _goal_row(con, payload["device_id"])
    g = con.execute("SELECT title FROM day_goal WHERE id=?", (payload["goal_id"],)).fetchone()
    if dev is None or g is None:
        return "Цель дня выполнена. Подробности недоступны. Посмотреть: /goal"
    return texts.goal_done(dev["tname"], dev["label"], g["title"], payload["day"])


def _render_goal_claim(con: sqlite3.Connection, payload: dict) -> tuple[str, list[list[Button]]]:
    c = con.execute("SELECT * FROM day_goal_claim WHERE id=?", (payload["claim_id"],)).fetchone()
    dev = _goal_row(con, c["device_id"]) if c else None
    g = con.execute("SELECT title, items_json FROM day_goal WHERE id=?", (c["goal_id"],)).fetchone() if c else None
    if c is None or dev is None or g is None:
        return "Подросток просит засчитать пункт цели дня. Подробности недоступны. Посмотреть: /goal", []
    item = next((i["title"] for i in json.loads(g["items_json"]) if i["id"] == c["item_id"]), "")
    text = texts.goal_claim(dev["tname"], dev["label"], g["title"], item, c["status"])
    if c["status"] != "pending":
        return text, []
    return text, [[Button("Засчитать", callback_data=f"gc:y:{c['id']}"), Button("Нет", callback_data=f"gc:n:{c['id']}")]]


def render(con: sqlite3.Connection, row: sqlite3.Row) -> tuple[int, str]:
    """(chat_id, текст) для строки очереди. Нет данных — нейтральный текст, а не молчание."""
    chat_id, text, _ = render_full(con, row)
    return chat_id, text


def render_full(con: sqlite3.Connection, row: sqlite3.Row, miniapp_url: str = "") -> tuple[int, str, list[list[Button]]]:
    if row["kind"] == "advice":
        parent = con.execute("SELECT telegram_user_id FROM parent WHERE id=?", (row["parent_id"],)).fetchone()
        text, rows = _render_advice(con, json.loads(row["payload_json"]), miniapp_url)
        return int(parent["telegram_user_id"]), text, rows
    if row["kind"] == "goal_claim":
        parent = con.execute("SELECT telegram_user_id FROM parent WHERE id=?", (row["parent_id"],)).fetchone()
        text, rows = _render_goal_claim(con, json.loads(row["payload_json"]))
        return int(parent["telegram_user_id"]), text, rows
    return (*_render_plain(con, row), [])


def _render_plain(con: sqlite3.Connection, row: sqlite3.Row) -> tuple[int, str]:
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
    if kind == "tamper" and payload["kind"] == "measures_report":   # не попытка обхода (ADR-022)
        return chat_id, _render_measures_report(con, payload)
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
        if payload["kind"] == "device_silent":
            return chat_id, texts.device_silent(dev["tname"], dev["label"], payload["since"], texts.tz_of(dev["tz"]))
        if payload["kind"] == "device_back":
            return chat_id, texts.device_back(dev["tname"], dev["label"], payload["since"], payload["back_at"],
                                              int(payload.get("minutes", 0)), payload.get("reason", "unknown"), texts.tz_of(dev["tz"]))
        return chat_id, texts.tamper(dev["tname"], dev["label"], payload["kind"], payload["occurred_at"], texts.tz_of(dev["tz"]))
    if kind == "appeal":
        return chat_id, _render_appeal(con, payload)
    if kind == "goal_done":
        return chat_id, _render_goal_done(con, payload)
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


def _claim(con: sqlite3.Connection, limit: int, miniapp_url: str = "") -> list[tuple[str, int, str, str, list[list[Button]]]]:
    """Забирает готовые к отправке строки и собирает тексты. (id, chat_id, text, kind, кнопки)."""
    now = clock.iso(clock.now())
    rows = con.execute("SELECT * FROM notification_outbox WHERE status='pending' AND next_attempt_at<=? "
                       "ORDER BY (kind='red_flag_urgent') DESC, created_at, id LIMIT ?", (now, limit)).fetchall()
    out = []
    for r in rows:
        chat_id, text, rows_ = render_full(con, r, miniapp_url)
        con.execute("UPDATE notification_outbox SET status='sending', claimed_at=? WHERE id=? AND status='pending'", (now, r["id"]))
        out.append((r["id"], chat_id, text, r["kind"], rows_))
    return out


async def flush(db: Database, sender: Sender, *, digest_window_seconds: int = 1800, limit: int = 50,
                miniapp_url: str = "") -> FlushResult:
    res = FlushResult()
    with db.transaction() as con:
        _reset_stale(con)
        res.digests_made = merge_digests(con, digest_window_seconds)
    with db.transaction() as con:
        batch = _claim(con, limit, miniapp_url)
    for nid, chat_id, text, kind, keyboard in batch:
        try:
            if keyboard:
                await sender.send(chat_id, text, buttons=keyboard)
            else:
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
                if con.execute("SELECT 1 FROM notification_outbox WHERE id=? AND dedup_key LIKE 'measures_report:%'", (nid,)).fetchone():
                    health.record(con, "measures", "success", reason="delivered", family_id=fam)
                if kind == "advice":
                    health.record(con, "advice", "success", reason="delivered", family_id=fam)
                elif kind in ("goal_done", "goal_claim"):
                    health.record(con, "day_goal", "success", reason=f"delivered:{kind}", family_id=fam)
            res.sent += 1
    return res
