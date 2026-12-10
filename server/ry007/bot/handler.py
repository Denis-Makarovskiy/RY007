"""Логика бота: апдейт Telegram (dict) -> список ответов. Без сети и без python-telegram-bot, тестируется напрямую.

Кто пишет, берётся только из `message.from.id` самого апдейта (не из текста). Работаем только в личном чате. Текст
сообщения — ввод пользователя: команды разбираем по первому слову, остальное — данные. Изменяющие команды выполняются в
одной транзакции с отметкой `bot_update` (повторная доставка того же апдейта второй раз ничего не делает)."""
from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import timedelta

from .. import audit, clock, devices, families, health, parent_service, provisioning
from ..ctx import Ctx
from ..errors import ApiError
from ..mcp import tokens as mcp_tokens
from ..notify import texts
from ..parent_service import Actor

NAME_MAX = 50
STATE_TTL = timedelta(minutes=10)
FLAGS_SHOWN = 10
_NAME_OK = re.compile(r"^[^\x00-\x1f\x7f/]{1,50}$")
STATUS_RU = {"ok": "на связи", "unknown": "неизвестно", "revoked": "отключено"}
REASON_RU = {"never_contacted": "устройство ещё ни разу не выходило на связь",
             "stale": "давно нет данных", "no_data": "нет данных"}

HELP = ("Что я умею:\n"
        "/add_phone — код для привязки телефона подростка\n"
        "/status — устройства и когда они выходили на связь\n"
        "/flags — последние красные флажки\n"
        "/mcp_token — токен для подключения Claude или GPT (показывается один раз)\n"
        "/mcp_revoke — отозвать все токены\n"
        "/help — эта подсказка")


@dataclass(frozen=True)
class Reply:
    chat_id: int
    text: str
    button: tuple[str, str] | None = None   # (подпись, ссылка на Mini App)
    photo: bytes | None = None               # картинка (PNG); text тогда идёт подписью
    menu_button: bool = False                # транспорт ставит этому чату постоянную кнопку меню «Семья» (Mini App)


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
        if command == "add_phone":
            return self._add_phone_ask(update_id, tg_id, actor)
        if command == "status":
            return self._status(tg_id, actor)
        if command == "flags":
            return self._flags(tg_id, actor)
        if command == "mcp_token":
            return self._mcp_token(update_id, tg_id, actor)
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

    def _free_text(self, update_id: int, tg_id: int, actor: Actor, text: str) -> list[Reply]:
        with self.ctx.db.read() as con:
            st = con.execute("SELECT state, expires_at FROM bot_state WHERE telegram_user_id=?", (tg_id,)).fetchone()
        if st is None or st["expires_at"] <= clock.iso(clock.now()) or st["state"] != "await_teen_name":
            return [Reply(tg_id, "Я понимаю только команды.\n\n" + HELP)]
        return self._add_phone_finish(update_id, tg_id, actor, text)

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

    def _mcp_token(self, update_id: int, tg_id: int, actor: Actor) -> list[Reply]:
        with self.ctx.db.transaction() as con:
            if not self._claim(con, update_id):
                return []
            issued = mcp_tokens.issue(con, actor, max_active=self.settings.mcp_max_tokens_per_parent,
                                      request_id=f"tg-update-{update_id}")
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


