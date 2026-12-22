"""Логика бота: апдейт Telegram (dict) -> список ответов. Без сети и без python-telegram-bot, тестируется напрямую.

Кто пишет, берётся только из `message.from.id` самого апдейта (не из текста). Работаем только в личном чате. Текст
сообщения — ввод пользователя: команды разбираем по первому слову, остальное — данные. Изменяющие команды выполняются в
одной транзакции с отметкой `bot_update` (повторная доставка того же апдейта второй раз ничего не делает)."""
from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from datetime import timedelta

from .. import advice, audit, clock, devices, families, health, outcomes, parent_service, provisioning
from .. import advice_limits
from ..ctx import Ctx
from ..errors import ApiError
from ..mcp import tokens as mcp_tokens
from ..notify import texts
from ..notify.outbox import Button, Keyboard
from ..parent_service import Actor

NAME_MAX = 50
STATE_TTL = timedelta(minutes=10)
ADVICE_WAIT_STATE = "await_advice_reason"
_CALLBACK = re.compile(r"^adv:(y|n):([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$")
FLAGS_SHOWN = 10
_GOAL_CALLBACK = re.compile(r"^gc:(y|n):([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$")
_NAME_OK = re.compile(r"^[^\x00-\x1f\x7f/]{1,50}$")
STATUS_RU = {"ok": "на связи", "unknown": "неизвестно", "revoked": "отключено"}
REASON_RU = {"never_contacted": "устройство ещё ни разу не выходило на связь",
             "stale": "давно нет данных", "no_data": "нет данных"}

HELP = ("Что я умею:\n"
        "/add_phone — код для привязки телефона подростка\n"
        "/status — устройства и когда они выходили на связь\n"
        "/flags — последние красные флажки\n"
        "/day — итоги дня по телефонам (/day вчера, /day 2026-12-14)\n"
        "/effect — итог по мерам: сработали ли и что изменилось (/effect вчера, /effect 2026-12-14)\n"
        "/goal — цель дня: прогресс за сегодня по телефонам\n"
        "/mcp_token — токен для подключения Claude или GPT (показывается один раз)\n"
        "/advisor_token — токен ИИ-помощника, который только советует (показывается один раз)\n"
        "/mcp_revoke — отозвать все токены\n"
        "/help — эта подсказка")


ASK_WHY = "Если хотите, одной фразой напишите, почему (необязательно). Помощник учтёт это в похожих случаях. Ждать буду 10 минут."


@dataclass(frozen=True)
class Reply:
    chat_id: int
    text: str
    button: tuple[str, str] | None = None   # (подпись, ссылка на Mini App)
    photo: bytes | None = None               # картинка (PNG); text тогда идёт подписью
    menu_button: bool = False                # транспорт ставит этому чату постоянную кнопку меню «Семья» (Mini App)
    inline: Keyboard = ()                    # инлайн-кнопки (ряды): callback_data или web_app


@dataclass(frozen=True)
class CallbackOutcome:
    """Результат нажатия инлайн-кнопки: ответ на callback, снятие клавиатуры с карточки и новые сообщения."""
    answer_id: str = ""
    answer_text: str = ""
    clear_keyboard: tuple[int, int] | None = None   # (chat_id, message_id)
    replies: list[Reply] = field(default_factory=list)


class BotHandler:
    def __init__(self, ctx: Ctx) -> None:
        self.ctx = ctx
        self.settings = ctx.settings
        self.key_sha256 = provisioning.key_sha256(ctx.signer.public_raw if ctx.signer else None)

    # --- вход -------------------------------------------------------------------------------------------------------
    def handle_update(self, update: dict) -> list[Reply]:
        msg = update.get("message") if isinstance(update, dict) else None
        if not isinstance(msg, dict) or not isinstance(msg.get("text"), str):
            return []
        sender, chat = msg.get("from"), msg.get("chat")
        if not isinstance(sender, dict) or not isinstance(sender.get("id"), int) or sender.get("is_bot"):
            return []
        if not isinstance(chat, dict) or chat.get("type") != "private":
            return []   # группы и каналы игнорируем: там отвечать нельзя и родитель не определяется
        update_id = update.get("update_id")
        if not isinstance(update_id, int):
            return []
        tg_id = sender["id"]
        text = msg["text"].strip()[:1000]
        command = ""
        if text.startswith("/"):
            first = text.split(maxsplit=1)[0]
            command = first[1:].split("@", 1)[0].lower()
        name = command or "text"
        with self.ctx.db.read() as con:   # уже выполненный изменяющий апдейт (повторная доставка) второй раз не обрабатываем
            if con.execute("SELECT 1 FROM bot_update WHERE update_id=?", (update_id,)).fetchone():
                return []
        try:
            replies = self._dispatch(update_id, tg_id, sender, command, text)
        except ApiError as e:
            health.record_failure(self.ctx.db, "bot", f"{name}:{e.error}")
            return [Reply(tg_id, e.detail or "Не получилось выполнить команду.")]
        except Exception:  # noqa: BLE001
            health.record_failure(self.ctx.db, "bot", f"{name}:internal_error")
            return [Reply(tg_id, "Что-то пошло не так. Попробуйте ещё раз чуть позже.")]
        health.record_success(self.ctx.db, "bot", name)
        return replies

    def _dispatch(self, update_id: int, tg_id: int, sender: dict, command: str, text: str) -> list[Reply]:
        if command == "start":
            return self._start(update_id, tg_id, sender)
        with self.ctx.db.read() as con:
            row = con.execute("SELECT id, family_id FROM parent WHERE telegram_user_id=?", (tg_id,)).fetchone()
        if row is None:
            return [Reply(tg_id, "Я вас пока не знаю. Нажмите /start, чтобы создать семью.")]
        actor = Actor(family_id=row["family_id"], parent_id=row["id"], channel="bot")
        if command:
            self._drop_advice_wait(tg_id)   # любая команда сбрасывает ожидание фразы «почему»
        if command == "add_phone":
            return self._add_phone_ask(update_id, tg_id, actor)
        if command == "status":
            return self._status(tg_id, actor)
        if command == "flags":
            return self._flags(tg_id, actor)
        if command == "day":
            return self._day(tg_id, actor, text)
        if command == "effect":
            return self._effect(tg_id, actor, text)
        if command == "goal":
            return self._goal(tg_id, actor)
        if command == "mcp_token":
            return self._mcp_token(update_id, tg_id, actor)
        if command == "advisor_token":
            return self._mcp_token(update_id, tg_id, actor, role="advisor")
        if command == "mcp_revoke":
            return self._mcp_revoke(update_id, tg_id, actor)
        if command in ("help", "cancel"):
            self._clear_state(tg_id)
            return [Reply(tg_id, HELP)]
        if command:
            return [Reply(tg_id, "Такой команды нет.\n\n" + HELP)]
        return self._free_text(update_id, tg_id, actor, text)

    def parent_chat_ids(self) -> list[int]:
        """Telegram-идентификаторы всех родителей из базы (для кнопки меню при запуске бота). Без сети."""
        with self.ctx.db.read() as con:
            return [r["telegram_user_id"] for r in con.execute("SELECT DISTINCT telegram_user_id FROM parent ORDER BY telegram_user_id")]

    # --- состояния разговора ------------------------------------------------------------------------------------------
    def _clear_state(self, tg_id: int) -> None:
        with self.ctx.db.transaction() as con:
            con.execute("DELETE FROM bot_state WHERE telegram_user_id=?", (tg_id,))

    def _drop_advice_wait(self, tg_id: int) -> None:
        with self.ctx.db.transaction() as con:
            con.execute("DELETE FROM bot_state WHERE telegram_user_id=? AND state=?", (tg_id, ADVICE_WAIT_STATE))

    def _free_text(self, update_id: int, tg_id: int, actor: Actor, text: str) -> list[Reply]:
        with self.ctx.db.read() as con:
            st = con.execute("SELECT state, data_json, expires_at FROM bot_state WHERE telegram_user_id=?", (tg_id,)).fetchone()
        live = st is not None and st["expires_at"] > clock.iso(clock.now())
        if live and st["state"] == ADVICE_WAIT_STATE:
            return self._advice_reason(update_id, tg_id, actor, text, json.loads(st["data_json"]).get("advice_id", ""))
        if not live or st["state"] != "await_teen_name":
            return [Reply(tg_id, "Я понимаю только команды.\n\n" + HELP)]
        return self._add_phone_finish(update_id, tg_id, actor, text)

    def _advice_reason(self, update_id: int, tg_id: int, actor: Actor, text: str, advice_id: str) -> list[Reply]:
        """Одна необязательная фраза «почему» после ответа на предложение: в предложение и в прецедент."""
        with self.ctx.db.transaction() as con:
            if not self._claim(con, update_id):
                return []
            con.execute("DELETE FROM bot_state WHERE telegram_user_id=?", (tg_id,))
            saved = advice.set_parent_reason(con, family_id=actor.family_id, parent_id=actor.parent_id, advice_id=advice_id, text=text)
        return [Reply(tg_id, "Записал, это поможет помощнику в похожих случаях." if saved else "Не получилось записать: ответ на это предложение уже не принимает пояснений.")]

    # --- нажатия инлайн-кнопок ---------------------------------------------------------------------------------------
    def handle_callback(self, update: dict) -> CallbackOutcome:
        """`callback_query` с кнопок карточки предложения (adv:y:<uuid> | adv:n:<uuid>). Родитель берётся из `from.id`
        самого апдейта, семья предложения должна совпасть. Повторная доставка того же апдейта ничего не делает."""
        cq = update.get("callback_query") if isinstance(update, dict) else None
        if not isinstance(cq, dict) or not isinstance(cq.get("id"), str):
            return CallbackOutcome()
        sender, msg = cq.get("from"), cq.get("message")
        update_id = update.get("update_id")
        if not isinstance(sender, dict) or not isinstance(sender.get("id"), int) or sender.get("is_bot") or not isinstance(update_id, int):
            return CallbackOutcome()
        out = CallbackOutcome(answer_id=cq["id"])
        chat = msg.get("chat") if isinstance(msg, dict) else None
        data = cq.get("data") if isinstance(cq.get("data"), str) else ""
        m = _CALLBACK.match(data) or _GOAL_CALLBACK.match(data)   # adv:y|n:<uuid> (предложение ИИ) или gc:y|n:<uuid> (цель дня: «Я сделал»)
        if m is None or not isinstance(chat, dict) or chat.get("type") != "private" or not isinstance(msg.get("message_id"), int):
            return out
        tg_id = sender["id"]
        with self.ctx.db.read() as con:
            if con.execute("SELECT 1 FROM bot_update WHERE update_id=?", (update_id,)).fetchone():
                return out
            row = con.execute("SELECT id, family_id FROM parent WHERE telegram_user_id=?", (tg_id,)).fetchone()
        if row is None:
            return CallbackOutcome(answer_id=cq["id"], answer_text="Я вас пока не знаю.")
        actor = Actor(family_id=row["family_id"], parent_id=row["id"], channel="bot")
        accept, advice_id = m.group(1) == "y", m.group(2)
        if data.startswith("gc:"):
            return self._goal_claim_callback(update_id, cq["id"], actor, chat, msg["message_id"], advice_id, accept)
        try:
            with self.ctx.db.transaction() as con:
                if not self._claim(con, update_id):
                    return out
                res = advice.decide(con, settings=self.settings, family_id=actor.family_id, parent_id=actor.parent_id,
                                    channel="bot", advice_id=advice_id, accept=accept, request_id=f"tg-update-{update_id}")
                text, final = self._advice_answer(con, actor, res)
                if res["result"] in ("accepted", "rejected"):
                    con.execute("INSERT OR REPLACE INTO bot_state(telegram_user_id, state, data_json, expires_at) VALUES(?,?,?,?)",
                                (tg_id, ADVICE_WAIT_STATE, json.dumps({"advice_id": advice_id}), clock.iso(clock.now() + advice_limits.WHY_WAIT)))
        except ApiError as e:
            health.record_failure(self.ctx.db, "bot", f"advice_callback:{e.error}", family_id=actor.family_id)
            return CallbackOutcome(answer_id=cq["id"], answer_text="Не получилось.", replies=[Reply(tg_id, e.detail or "Не получилось выполнить действие.")])
        except Exception:  # noqa: BLE001
            health.record_failure(self.ctx.db, "bot", "advice_callback:internal_error", family_id=actor.family_id)
            return CallbackOutcome(answer_id=cq["id"], answer_text="Ошибка.", replies=[Reply(tg_id, "Что-то пошло не так. Попробуйте ещё раз чуть позже.")])
        health.record_success(self.ctx.db, "bot", "advice_callback", family_id=actor.family_id)
        return CallbackOutcome(answer_id=cq["id"], answer_text=text.splitlines()[0][:190],
                               clear_keyboard=(chat["id"], msg["message_id"]) if final else None, replies=[Reply(tg_id, text)])

    def _goal_claim_callback(self, update_id: int, cq_id: str, actor: Actor, chat: dict, message_id: int, claim_id: str,
                             accept: bool) -> CallbackOutcome:
        """Кнопки «Засчитать» / «Нет» под сообщением «просит засчитать пункт» (ADR-019). Родитель и семья — из апдейта."""
        tg_id = chat["id"]
        try:
            with self.ctx.db.transaction() as con:
                if not self._claim(con, update_id):
                    return CallbackOutcome(answer_id=cq_id)
                res = parent_service.decide_goal_claim(con, actor, claim_id=claim_id, accept=accept, request_id=f"tg-update-{update_id}")
        except ApiError as e:
            health.record_failure(self.ctx.db, "bot", f"goal_callback:{e.error}", family_id=actor.family_id)
            return CallbackOutcome(answer_id=cq_id, answer_text="Не получилось.", replies=[Reply(tg_id, e.detail or "Не получилось выполнить действие.")])
        except Exception:  # noqa: BLE001
            health.record_failure(self.ctx.db, "bot", "goal_callback:internal_error", family_id=actor.family_id)
            return CallbackOutcome(answer_id=cq_id, answer_text="Ошибка.", replies=[Reply(tg_id, "Что-то пошло не так. Попробуйте ещё раз чуть позже.")])
        r = res["result"]
        if r == "accepted":
            text = f"Засчитано: {texts.quote(res.get('item_title'), 60)}." + (" Цель дня выполнена." if res.get("completed") else "")
        elif r == "rejected":
            text = "Не засчитано."
        elif r == "expired":
            text = "Срок вышел: день прошёл или цель снята."
        elif r == "already_decided":
            text = "Уже решено."
        else:
            text = "Заявка не найдена."
        health.record_success(self.ctx.db, "bot", "goal_callback", family_id=actor.family_id)
        return CallbackOutcome(answer_id=cq_id, answer_text=text[:190], clear_keyboard=(chat["id"], message_id), replies=[Reply(tg_id, text)])

    def _advice_answer(self, con, actor: Actor, res: dict) -> tuple[str, bool]:
        """(текст ответа родителю, снимать ли клавиатуру с карточки)."""
        r = res["result"]
        if r == "accepted":
            m = res["measure"]
            tz = texts.tz_of(con.execute("SELECT timezone FROM family WHERE id=?", (actor.family_id,)).fetchone()["timezone"])
            return (f"Мера включена: {texts.measure_words(m['kind'], m['target_kind'], m['target'], m['params'])}, до "
                    f"{texts.fmt_time(m['expires_at'], tz)}.\n{ASK_WHY}", True)
        if r == "rejected":
            return f"Отклонено.\n{ASK_WHY}", True
        if r == "already_decided":
            return "Уже решено.", True
        if r == "expired":
            return "Срок ответа истёк.", True
        if r == "not_found":
            return "Предложение не найдено.", True
        why = {"device_gone": "устройство отключено", "principle_inactive": "принцип выключен",
               "duplicate_measure": "такая мера уже действует"}.get(res.get("reason"), "условия изменились")
        return f"Мера не включена: {why}.\nПредложение осталось открытым: можно нажать «Нет».", False

    # --- команды ----------------------------------------------------------------------------------------------------
    def _claim(self, con, update_id: int) -> bool:
        cur = con.execute("INSERT OR IGNORE INTO bot_update(update_id, received_at) VALUES(?,?)",
                          (update_id, clock.iso(clock.now())))
        return cur.rowcount == 1

    def _start(self, update_id: int, tg_id: int, sender: dict) -> list[Reply]:
        allowed = self.settings.bot_allowed_telegram_ids
        miniapp = ("Открыть приложение", self.settings.miniapp_url) if self.settings.miniapp_url else None
        menu = bool(self.settings.miniapp_url)
        with self.ctx.db.transaction() as con:
            exists = con.execute("SELECT 1 FROM parent WHERE telegram_user_id=?", (tg_id,)).fetchone()
            if exists:
                return [Reply(tg_id, "Вы уже зарегистрированы. Что я умею — в /help.", miniapp, menu_button=menu)]
            if allowed and tg_id not in allowed:
                raise ApiError(403, "forbidden", "Этот бот пока закрыт для новых семей.")
            if not self._claim(con, update_id):
                return []
            display = " ".join(str(sender.get(k) or "").strip() for k in ("first_name", "last_name")).strip()[:100] or "Родитель"
            with audit.channel("bot"):
                families.create_family(con, name="Моя семья", timezone=self.settings.default_timezone,
                                       parent_telegram_user_id=tg_id, parent_display_name=display, teen_display_name=None,
                                       actor_type="parent", request_id=f"tg-update-{update_id}")
        return [Reply(tg_id, "Здравствуйте! Семья создана, вы в ней родитель.\n\n"
                             "Первый шаг: привяжите телефон подростка. Команда /add_phone выдаст одноразовый код.\n"
                             "Телефон открыт по умолчанию: ограничения появляются только по конкретной причине и на срок.\n\n" + HELP,
                      miniapp, menu_button=menu)]

    def _add_phone_ask(self, update_id: int, tg_id: int, actor: Actor) -> list[Reply]:
        with self.ctx.db.transaction() as con:
            con.execute("INSERT OR REPLACE INTO bot_state(telegram_user_id, state, data_json, expires_at) VALUES(?,?,?,?)",
                        (tg_id, "await_teen_name", "{}", clock.iso(clock.now() + STATE_TTL)))
            teens = [t["display_name"] for t in con.execute(
                "SELECT display_name FROM teen WHERE family_id=? ORDER BY created_at, id", (actor.family_id,))]
        hint = f"\nУже есть: {', '.join(texts.quote(t, 50) for t in teens)}. Напишите такое же имя, чтобы привязать ещё один телефон." if teens else ""
        return [Reply(tg_id, "Как зовут подростка? Напишите имя одним сообщением." + hint + "\nОтмена: /cancel")]

    def _add_phone_finish(self, update_id: int, tg_id: int, actor: Actor, text: str) -> list[Reply]:
        name = " ".join(text.split())
        if not _NAME_OK.match(name):
            return [Reply(tg_id, "Имя должно быть от 1 до 50 знаков, без служебных символов. Напишите ещё раз или /cancel.")]
        rid = f"tg-update-{update_id}"
        with self.ctx.db.transaction() as con:
            if not self._claim(con, update_id):
                return []
            teen = families.find_teen_by_name(con, actor.family_id, name)
            if teen is None:
                with audit.channel("bot"):
                    teen = families.add_teen(con, family_id=actor.family_id, parent_id=actor.parent_id, display_name=name, request_id=rid)
            code = parent_service.issue_enroll_code(con, actor, teen_id=teen["id"], ttl_seconds=self.settings.enroll_code_ttl_seconds,
                                                    request_id=rid)
            con.execute("DELETE FROM bot_state WHERE telegram_user_id=?", (tg_id,))
        minutes = max(self.settings.enroll_code_ttl_seconds // 60, 1)
        code_reply = Reply(tg_id, f"Шаг 2. Код привязки ({teen['display_name']}):\n\n{code['code']}\n\n"
                                  "Введите его на экране RY007 после того, как подросток согласится с условиями. "
                                  f"Код одноразовый и действует {minutes} мин. Не успели — /add_phone выдаст новый. "
                                  "Никому его не показывайте.")
        return [self._install_qr(tg_id, actor), code_reply]

    def _install_qr(self, tg_id: int, actor: Actor) -> Reply:
        """Шаг 1: QR установки агента. Нет данных о сборке — честно говорим, что QR не готов, и даём флажок нам."""
        steps = ("Шаг 1. Установка RY007 на телефон подростка:\n"
                 "1) сбросьте телефон до заводских настроек;\n"
                 "2) на экране приветствия 6 раз нажмите в одно место, откроется сканер;\n"
                 "3) отсканируйте этот QR и подключитесь к Wi-Fi, когда телефон попросит;\n"
                 "4) телефон сам скачает и поставит RY007, затем откроется экран RY007 с условиями для подростка.")
        png, reason = provisioning.install_qr(self.settings, self.ctx.signer.public_raw if self.ctx.signer else None)
        if png is not None:
            health.record_success(self.ctx.db, "bot", "install_qr_shown", family_id=actor.family_id)
            return Reply(tg_id, steps, photo=png)
        health.record_failure(self.ctx.db, "bot", f"install_qr_unavailable:{reason}", family_id=actor.family_id)
        return Reply(tg_id, "Шаг 1. QR установки RY007 пока не готов: на сервере ещё нет данных о подписанной сборке агента. "
                            "Администратор видит это у себя. Когда сборка будет готова, /add_phone пришлёт QR. Код ниже пригодится после установки.")

    def _status(self, tg_id: int, actor: Actor) -> list[Reply]:
        with self.ctx.db.read() as con:
            fam = con.execute("SELECT timezone FROM family WHERE id=?", (actor.family_id,)).fetchone()
            tz = texts.tz_of(fam["timezone"])
            teens = {t["id"]: t["display_name"] for t in con.execute("SELECT id, display_name FROM teen WHERE family_id=?", (actor.family_id,))}
            lines = []
            for d in parent_service.list_devices(con, actor):
                st = parent_service.device_state(con, actor, d["id"], self.settings)
                reason = f" ({REASON_RU.get(st['reason'], st['reason'])})" if st.get("reason") else ""
                contact = texts.age_text(st["last_contact_age_seconds"]) if st["last_contact_age_seconds"] is not None else "ещё не выходило"
                lines.append(f"• {teens.get(d['teen_id'], 'Подросток')}, {texts.quote(d['label'], 60)}\n"
                             f"  Статус: {st['status']} — {STATUS_RU[st['status']]}{reason}\n"
                             f"  Последний контакт: {contact} ({texts.fmt_time(st['last_contact_at'], tz)})\n"
                             f"  {devices.terms_text(st['terms']['version'], st['terms']['accepted_at'], tz)}")
        if not lines:
            return [Reply(tg_id, "Устройств пока нет. Привязать телефон: /add_phone")]
        note = "\n\n«Неизвестно» значит, что свежих данных нет, а не что всё хорошо."
        return [Reply(tg_id, "Устройства семьи:\n\n" + "\n\n".join(lines) + note)]

    def _flags(self, tg_id: int, actor: Actor) -> list[Reply]:
        with self.ctx.db.read() as con:
            tz = texts.tz_of(con.execute("SELECT timezone FROM family WHERE id=?", (actor.family_id,)).fetchone()["timezone"])
            flags = parent_service.list_red_flags(con, actor, limit=FLAGS_SHOWN)
        if not flags:
            return [Reply(tg_id, "Красных флажков нет. Если телефон давно молчит, смотрите /status: «неизвестно» не значит «всё хорошо».")]
        body = "\n\n".join(texts.flag_block(f, tz) for f in flags)
        text = f"Последние красные флажки ({len(flags)}):\n\n{body}\n\n{texts.QUOTE_NOTE}"
        return [Reply(tg_id, text if len(text) <= 3900 else text[:3880].rstrip() + "…")]

    def _day(self, tg_id: int, actor: Actor, text: str) -> list[Reply]:
        """/day [вчера | ГГГГ-ММ-ДД]: короткие итоги дня по каждому телефону семьи (ADR-017). Обычный текст, без разметки."""
        arg = text.split(maxsplit=1)[1].strip().lower() if len(text.split(maxsplit=1)) > 1 else ""
        date = None
        if arg in ("вчера", "yesterday"):
            with self.ctx.db.read() as con:
                tz = texts.tz_of(con.execute("SELECT timezone FROM family WHERE id=?", (actor.family_id,)).fetchone()["timezone"])
            date = (clock.now().astimezone(tz).date() - timedelta(days=1)).isoformat()
        elif arg:
            date = arg
        with self.ctx.db.read() as con:
            teens = {t["id"]: t["display_name"] for t in con.execute("SELECT id, display_name FROM teen WHERE family_id=?", (actor.family_id,))}
            devs = [d for d in parent_service.list_devices(con, actor) if d.get("status") != "revoked"]
        if not devs:
            return [Reply(tg_id, "Устройств пока нет. Привязать телефон: /add_phone")]
        out = []
        for d in devs:
            rep = parent_service.day_report(self.ctx, actor, d["id"], date)
            out.append(texts.day_text(rep, teens.get(d["teen_id"], "Подросток"), d["label"]))
        body = "\n\n".join(out)
        return [Reply(tg_id, body if len(body) <= 3900 else body[:3880].rstrip() + "…")]

    def _effect(self, tg_id: int, actor: Actor, text: str) -> list[Reply]:
        """/effect [вчера | ГГГГ-ММ-ДД]: итог по мерам за сутки до 09:00 по каждому телефону (ADR-022). Дата — день окончания суток;
        без неё — последние закончившиеся, «вчера» — предыдущие перед ними."""
        parts = text.split(maxsplit=1)
        arg = parts[1].strip().lower() if len(parts) > 1 else ""
        date = arg or None
        with self.ctx.db.read() as con:
            if arg in ("вчера", "yesterday"):
                tz = texts.tz_of(con.execute("SELECT timezone FROM family WHERE id=?", (actor.family_id,)).fetchone()["timezone"])
                date = (outcomes.latest_date(clock.now(), tz) - timedelta(days=1)).isoformat()
            teens = {t["id"]: t["display_name"] for t in con.execute("SELECT id, display_name FROM teen WHERE family_id=?", (actor.family_id,))}
            devs = [d for d in parent_service.list_devices(con, actor) if d.get("status") != "revoked"]
        if not devs:
            return [Reply(tg_id, "Устройств пока нет. Привязать телефон: /add_phone")]
        out = [texts.measures_report_text(parent_service.measures_report(self.ctx, actor, d["id"], date),
                                          teens.get(d["teen_id"], "Подросток"), d["label"]) for d in devs]
        body = "\n\n".join(out)
        return [Reply(tg_id, body if len(body) <= 3900 else body[:3880].rstrip() + "…")]

    def _goal(self, tg_id: int, actor: Actor) -> list[Reply]:
        """/goal: цель дня и прогресс за сегодня по каждому телефону (ADR-019). Обычный текст, без разметки."""
        with self.ctx.db.read() as con:
            teens = {t["id"]: t["display_name"] for t in con.execute("SELECT id, display_name FROM teen WHERE family_id=?", (actor.family_id,))}
            devs = [d for d in parent_service.list_devices(con, actor) if d.get("status") != "revoked"]
            if not devs:
                return [Reply(tg_id, "Устройств пока нет. Привязать телефон: /add_phone")]
            out = [texts.goal_text(parent_service.day_goal_status(con, actor, d["id"]), teens.get(d["teen_id"], "Подросток"), d["label"])
                   for d in devs]
        body = "\n\n".join(out) + "\n\nЗадать или изменить цель: Mini App, экран устройства, «Цель дня»."
        return [Reply(tg_id, body if len(body) <= 3900 else body[:3880].rstrip() + "…")]

    def _mcp_token(self, update_id: int, tg_id: int, actor: Actor, role: str = "parent") -> list[Reply]:
        with self.ctx.db.transaction() as con:
            if not self._claim(con, update_id):
                return []
            issued = mcp_tokens.issue(con, actor, max_active=self.settings.mcp_max_tokens_per_parent,
                                      request_id=f"tg-update-{update_id}", role=role)
        if role == "advisor":
            return [Reply(tg_id, "Токен ИИ-помощника, который только советует (показываю один раз, сохраните сразу):\n\n"
                                 f"{issued['token']}\n\n"
                                 "Он может смотреть данные и предлагать меры карточкой вам; создавать и снимать меры, менять настройки и "
                                 "принципы он не может. Годится для просмотра по расписанию. Никому не отправляйте. "
                                 "Потеряли или показали не тому — /mcp_revoke (отзовёт все токены).\n"
                                 "Подключение: адрес сервера + /mcp, в заголовке Authorization: Bearer и этот токен.")]
        return [Reply(tg_id, "Токен для Claude или GPT (показываю один раз, сохраните сразу):\n\n"
                             f"{issued['token']}\n\n"
                             "Он даёт те же права, что у вас: смотреть устройства и менять меры. Никому не отправляйте. "
                             "Потеряли или показали не тому — /mcp_revoke.\n"
                             "Подключение: адрес сервера + /mcp, в заголовке Authorization: Bearer и этот токен.")]

    def _mcp_revoke(self, update_id: int, tg_id: int, actor: Actor) -> list[Reply]:
        with self.ctx.db.transaction() as con:
            if not self._claim(con, update_id):
                return []
            n = mcp_tokens.revoke_all(con, actor, request_id=f"tg-update-{update_id}")
        if n == 0:
            return [Reply(tg_id, "Действующих токенов нет.")]
        return [Reply(tg_id, f"Отозвано токенов: {n}. Подключения Claude и GPT по ним больше не работают. Новый — /mcp_token.")]


