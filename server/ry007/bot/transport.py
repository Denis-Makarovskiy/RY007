"""Транспорт бота: long polling через python-telegram-bot. Тонкая обёртка над `BotHandler` и `outbox.flush`;
в тестах не запускается (там нужна сеть). Запуск: `python -m ry007.bot` (отдельный процесс, общая база с веб-сервером)."""
from __future__ import annotations

import asyncio
import logging

from .. import health, migrations
from ..config import Settings
from ..ctx import Ctx
from ..db import Database
from ..notify import outbox
from ..signing import load_signer
from .handler import BotHandler, Reply

log = logging.getLogger("ry007.bot")
FLUSH_INTERVAL_SECONDS = 10


class TelegramSender:
    """Реализация `outbox.Sender` поверх Bot API. Без parse_mode: текст уходит как есть, разметки нет."""

    def __init__(self, bot) -> None:  # noqa: ANN001 — telegram.Bot
        self.bot = bot

    async def send(self, chat_id: int, text: str, *, button: tuple[str, str] | None = None, photo: bytes | None = None) -> None:
        from telegram import InlineKeyboardButton, InlineKeyboardMarkup, LinkPreviewOptions, WebAppInfo
        markup = None
        if button:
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


async def _flush_loop(ctx: Ctx, sender: TelegramSender) -> None:
    while True:
        try:
            await outbox.flush(ctx.db, sender, digest_window_seconds=ctx.settings.digest_window_seconds)
        except Exception:  # noqa: BLE001 — цикл не должен умирать из-за одного сбоя
            log.exception("outbox flush failed")
        await asyncio.sleep(FLUSH_INTERVAL_SECONDS)


def build_application(settings: Settings):  # noqa: ANN201
    from telegram.ext import Application, MessageHandler, filters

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
            await sender.send(r.chat_id, r.text, button=r.button, photo=r.photo)
            if r.menu_button:
                await set_menu_button(context.bot, ctx, r.chat_id)

    async def post_init(app) -> None:  # noqa: ANN001
        app.bot_data["flush_task"] = asyncio.create_task(_flush_loop(ctx, TelegramSender(app.bot)))
        await set_menu_buttons_for_parents(app.bot, ctx, handler)

    app = Application.builder().token(settings.telegram_bot_token).post_init(post_init).build()
    app.add_handler(MessageHandler(filters.TEXT & filters.ChatType.PRIVATE, on_message))
    return app


def main() -> None:
    logging.basicConfig(level=logging.INFO)
    # httpx пишет адреса запросов (в них токен бота) на уровне INFO: приглушаем
    logging.getLogger("httpx").setLevel(logging.WARNING)
    build_application(Settings.from_env()).run_polling(allowed_updates=["message"])
