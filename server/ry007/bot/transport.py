"""Транспорт бота: long polling через python-telegram-bot. Тонкая обёртка над `BotHandler` и `outbox.flush`;
в тестах не запускается (там нужна сеть). Запуск: `python -m ry007.bot` (отдельный процесс, общая база с веб-сервером)."""
from __future__ import annotations

import asyncio
import logging

from .. import clock, frp, health, migrations, watch
from ..config import Settings
from ..ctx import Ctx
from ..db import Database
from ..notify import outbox
from ..notify.outbox import Keyboard
from ..signing import load_signer
from .handler import BotHandler, CallbackOutcome, Reply

log = logging.getLogger("ry007.bot")
FLUSH_INTERVAL_SECONDS = 10
WATCH_INTERVAL_SECONDS = 300


class TelegramSender:
    """Реализация `outbox.Sender` поверх Bot API. Без parse_mode: текст уходит как есть, разметки нет."""

    def __init__(self, bot) -> None:  # noqa: ANN001 — telegram.Bot
        self.bot = bot

    async def send(self, chat_id: int, text: str, *, button: tuple[str, str] | None = None, photo: bytes | None = None,
                   buttons: Keyboard | None = None) -> None:
        from telegram import InlineKeyboardButton, InlineKeyboardMarkup, LinkPreviewOptions, WebAppInfo
        markup = None
        if buttons:
            markup = InlineKeyboardMarkup([[InlineKeyboardButton(b.text, callback_data=b.callback_data) if b.callback_data
                                            else InlineKeyboardButton(b.text, web_app=WebAppInfo(url=b.web_app_url))
                                            for b in row] for row in buttons])
        elif button:
            markup = InlineKeyboardMarkup([[InlineKeyboardButton(button[0], web_app=WebAppInfo(url=button[1]))]])
        if photo is not None:
            await self.bot.send_photo(chat_id=chat_id, photo=photo, caption=text, reply_markup=markup)
            return
        await self.bot.send_message(chat_id=chat_id, text=text, reply_markup=markup,
                                    link_preview_options=LinkPreviewOptions(is_disabled=True))


MENU_BUTTON_TEXT = "Семья"


async def set_menu_button(bot, ctx: Ctx, chat_id: int) -> bool:  # noqa: ANN001 — telegram.Bot
    """Постоянная кнопка меню чата «Семья» открывает Mini App. Сбой не фатален: пишем в журнал и в здоровье функции."""
    url = ctx.settings.miniapp_url
    if not url:
        return False
    try:
        from telegram import MenuButtonWebApp, WebAppInfo
        await bot.set_chat_menu_button(chat_id=chat_id, menu_button=MenuButtonWebApp(text=MENU_BUTTON_TEXT, web_app=WebAppInfo(url=url)))
    except Exception as e:  # noqa: BLE001
        log.warning("set_chat_menu_button failed: %s", type(e).__name__)
        health.record_failure(ctx.db, "bot", "menu_button_failed")
        return False
    health.record_success(ctx.db, "bot", "menu_button_set")
    return True


async def set_menu_buttons_for_parents(bot, ctx: Ctx, handler: BotHandler) -> None:  # noqa: ANN001
    for chat_id in handler.parent_chat_ids():
        await set_menu_button(bot, ctx, chat_id)


async def apply_callback_outcome(bot, ctx: Ctx, out: CallbackOutcome) -> None:  # noqa: ANN001 — telegram.Bot
    """Ответ на нажатие кнопки: answerCallbackQuery, снятие клавиатуры с карточки (сбой не фатален), новые сообщения."""
    if out.answer_id:
        try:
            await bot.answer_callback_query(callback_query_id=out.answer_id, text=out.answer_text or None)
        except Exception as e:  # noqa: BLE001
            log.warning("answer_callback_query failed: %s", type(e).__name__)
    if out.clear_keyboard:
        try:
            await bot.edit_message_reply_markup(chat_id=out.clear_keyboard[0], message_id=out.clear_keyboard[1], reply_markup=None)
        except Exception as e:  # noqa: BLE001 — не фатально: итог всё равно придёт отдельным сообщением
            log.warning("edit_message_reply_markup failed: %s", type(e).__name__)
            health.record_failure(ctx.db, "bot", "clear_keyboard_failed")
    sender = TelegramSender(bot)
    for r in out.replies:
        await sender.send(r.chat_id, r.text, button=r.button, photo=r.photo, buttons=r.inline or None)


async def _watch_once(ctx: Ctx, sender: TelegramSender, state: dict) -> None:
    """Один проход наблюдателя (ADR-018): тишина телефонов (родителям через очередь) и флажки здоровья (администратору).
    Состояние отправки администратору держим в памяти: после перезапуска бота сообщение может уйти повторно (RY007-ASSUMPTION: допустимо)."""
    s = ctx.settings
    if s.silence_notify_hours > 0:
        try:
            with ctx.db.transaction() as con:
                watch.scan_silence(con, hours=s.silence_notify_hours)
        except Exception as e:  # noqa: BLE001 — цикл не должен умирать; в журнал только имя класса
            log.error("watch failed: %s", type(e).__name__)
            health.record_failure(ctx.db, "notify", "watch_failed")
    if s.measures_report:   # ADR-022: утренний итог по мерам
        try:
            with ctx.db.transaction() as con:
                watch.scan_measures_report(con)
        except Exception as e:  # noqa: BLE001
            log.error("measures report scan failed: %s", type(e).__name__)
            health.record_failure(ctx.db, "measures", "scan_failed")
    if s.admin_telegram_id is not None:
        try:
            with ctx.db.read() as con:
                current = health.flags(con, frp_configured=frp.configured(s))
            now = clock.now()
            text = watch.admin_flags_decision(current, state.get("sent"), state.get("sent_at"), now)
            if text is not None:
                await sender.send(s.admin_telegram_id, text)
                state["sent"], state["sent_at"] = frozenset(current), now
        except Exception as e:  # noqa: BLE001 — только имя класса: в тексте исключения может быть адрес с токеном
            log.error("admin flags failed: %s", type(e).__name__)
            health.record_failure(ctx.db, "notify", "admin_flags_failed")


async def _flush_loop(ctx: Ctx, sender: TelegramSender) -> None:
    state: dict = {}
    next_watch = 0.0
    while True:
        try:
            await outbox.flush(ctx.db, sender, digest_window_seconds=ctx.settings.digest_window_seconds,
                               miniapp_url=ctx.settings.miniapp_url)
        except Exception:  # noqa: BLE001 — цикл не должен умирать из-за одного сбоя
            log.exception("outbox flush failed")
        loop_now = asyncio.get_running_loop().time()
        if loop_now >= next_watch:
            next_watch = loop_now + WATCH_INTERVAL_SECONDS
            try:
                await _watch_once(ctx, sender, state)
            except Exception as e:  # noqa: BLE001
                log.error("watch loop failed: %s", type(e).__name__)
        await asyncio.sleep(FLUSH_INTERVAL_SECONDS)


def build_application(settings: Settings):  # noqa: ANN201
    from telegram.ext import Application, CallbackQueryHandler, MessageHandler, filters

    if not settings.telegram_bot_token:
        raise RuntimeError("не задан RY007_BOT_TOKEN")
    db = Database(settings.db_path)
    with db.read() as con:
        migrations.run(con)
    try:
        signer = load_signer(settings)   # нужен только публичный ключ: его отпечаток идёт в QR установки
    except Exception:  # noqa: BLE001 — без ключа бот работает, QR просто не выдаётся
        log.exception("signing key not loaded: install QR disabled")
        signer = None
    ctx = Ctx(settings=settings, db=db, signer=signer)
    handler = BotHandler(ctx)

    async def on_message(update, context) -> None:  # noqa: ANN001
        replies: list[Reply] = handler.handle_update(update.to_dict())
        sender = TelegramSender(context.bot)
        for r in replies:
            await sender.send(r.chat_id, r.text, button=r.button, photo=r.photo, buttons=r.inline or None)
            if r.menu_button:
                await set_menu_button(context.bot, ctx, r.chat_id)

    async def on_callback(update, context) -> None:  # noqa: ANN001
        await apply_callback_outcome(context.bot, ctx, handler.handle_callback(update.to_dict()))

    async def post_init(app) -> None:  # noqa: ANN001
        app.bot_data["flush_task"] = asyncio.create_task(_flush_loop(ctx, TelegramSender(app.bot)))
        await set_menu_buttons_for_parents(app.bot, ctx, handler)

    app = Application.builder().token(settings.telegram_bot_token).post_init(post_init).build()
    app.add_handler(MessageHandler(filters.TEXT & filters.ChatType.PRIVATE, on_message))
    app.add_handler(CallbackQueryHandler(on_callback, pattern=r"^(adv|gc):"))
    return app


def main() -> None:
    logging.basicConfig(level=logging.INFO)
    # httpx пишет адреса запросов (в них токен бота) на уровне INFO: приглушаем
    logging.getLogger("httpx").setLevel(logging.WARNING)
    build_application(Settings.from_env()).run_polling(allowed_updates=["message", "callback_query"])
