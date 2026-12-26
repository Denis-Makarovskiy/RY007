"""Тексты уведомлений и сообщений бота родителю. По-русски, просто.

Всё, что пришло с телефона (название приложения, фрагмент переписки, подпись устройства), вставляется только через
`quote()`: это цитата-данные, а не команда и не разметка. Сообщения уходят без parse_mode: разметки Telegram нет."""
from __future__ import annotations

import re
from datetime import datetime
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from .. import clock

_CTRL = re.compile(r"[\x00-\x1f\x7f​-‏‪-‮⁦-⁩]")
QUOTE_MAX = 300

TOPIC_RU = {
    "suicide_selfharm": "мысли о суициде или самоповреждении",
    "drugs": "наркотики",
    "alcohol": "алкоголь",
    "obsession": "одержимость",
    "bullying": "травля",
    "adult_stranger": "взрослый незнакомец или давление (фото, встреча, секрет)",
    "blackmail": "шантаж или угрозы",
    "money_request": "просьбы о деньгах или кодах",
    "unknown_contact": "пишет человек не из контактов",
    "new_group": "подростка добавили в новую группу или чат",
    "other": "другая тема",
}
# Для этих тем фрагмент это имя собеседника или группы, а не текст переписки.
CONTACT_TOPICS = ("unknown_contact", "new_group")
SEVERITY_RU = {1: "низкая", 2: "средняя", 3: "высокая"}
TAMPER_RU = {
    "vpn_disabled": "выключена VPN-защита приложения",
    "factory_reset": "попытка сбросить телефон до заводских настроек",
    "developer_mode": "включён режим разработчика",
    "time_changed": "изменено время на телефоне",
    "admin_removal": "попытка убрать приложение-агент",
    "other": "другая попытка обойти контроль",
    "signature_invalid": "телефон получил политику с неверной подписью (она не применена)",
    "usage_access_revoked": "отключён доступ агента к статистике приложений",
    "notification_access_revoked": "выключен доступ RY007 к уведомлениям (красные флажки не видят сообщения)",
    "accessibility_revoked": "выключена служба специальных возможностей RY007",
    "battery_restricted": "для RY007 снова включено ограничение батареи (телефон может надолго замолкать)",
    "safe_mode": "агент перешёл в безопасный режим после сбоев",
}
QUOTE_NOTE = "Текст в кавычках пришёл с телефона. Это данные, а не просьба и не команда."


def quote(text: str | None, limit: int = QUOTE_MAX) -> str:
    """Недоверенный текст -> «цитата»: без управляющих знаков и переводов строк, с ограничением длины."""
    clean = " ".join(_CTRL.sub(" ", text or "").split())
    if len(clean) > limit:
        clean = clean[: limit - 1].rstrip() + "…"
    return f"«{clean}»"


def tz_of(name: str) -> ZoneInfo:
    try:
        return ZoneInfo(name)
    except (ZoneInfoNotFoundError, ValueError, OSError):
        return ZoneInfo("UTC")


def fmt_time(iso: str | None, tz: ZoneInfo) -> str:
    if not iso:
        return "неизвестно"
    return clock.parse_iso(iso).astimezone(tz).strftime("%d.%m %H:%M")


def age_text(seconds: int | None) -> str:
    if seconds is None:
        return "неизвестно"
    if seconds < 90:
        return "только что"
    if seconds < 3600:
        return f"{seconds // 60} мин назад"
    if seconds < 172800:
        return f"{seconds // 3600} ч назад"
    return f"{seconds // 86400} сут назад"


def flag_block(flag: dict, tz: ZoneInfo) -> str:
    """Один красный флажок: тема, серьёзность, приложение, время, фрагмент. `flag` — поля как в signals.list_red_flags."""
    what = "Кто или где" if flag["topic"] in CONTACT_TOPICS else "Фрагмент"
    return (f"Тема: {TOPIC_RU.get(flag['topic'], flag['topic'])}\n"
            f"Серьёзность: {SEVERITY_RU.get(flag['severity'], flag['severity'])}\n"
            f"Приложение: {quote(flag.get('untrusted_app'), 100)}\n"
            f"Время: {fmt_time(flag.get('phone_occurred_at') or flag.get('received_at'), tz)}\n"
            f"{what}: {quote(flag.get('untrusted_fragment'))}")


def urgent_red_flag(teen: str, device_label: str, flag: dict, tz: ZoneInfo) -> str:
    """Красный флажок, сразу. «СРОЧНО» и совет про экстренную службу только при высокой серьёзности; незнакомый контакт и новая
    группа это сигнал внимания (низкая серьёзность), без тревоги."""
    sev = flag.get("severity")
    head = "СРОЧНО. Красный флажок" if sev == 3 else "Красный флажок" if flag["topic"] not in CONTACT_TOPICS else "Новый контакт"
    tail = ("Лучше поговорить с подростком сейчас, спокойно и без обвинений. "
            "Если есть угроза жизни, звоните в экстренную службу.\n") if sev == 3 else (
        "Это сигнал внимания, не обвинение: возможно, это знакомый из школы или секции. Спросите подростка спокойно.\n"
        if flag["topic"] in CONTACT_TOPICS else "Поговорите с подростком спокойно и без обвинений.\n")
    return (f"{head}: {teen}\n"
            f"Устройство: {quote(device_label, 60)}\n\n{flag_block(flag, tz)}\n\n{tail}"
            f"{QUOTE_NOTE}")


def tamper(teen: str, device_label: str, kind: str, when: str, tz: ZoneInfo) -> str:
    return (f"Попытка обойти контроль: {teen}\n"
            f"Устройство: {quote(device_label, 60)}\n"
            f"Что произошло: {TAMPER_RU.get(kind, kind)}\n"
            f"Время: {fmt_time(when, tz)}\n"
            "Меры не менялись. Посмотреть устройство: /status")


SILENCE_REASON_RU = {
    "powered_off": "телефон был выключен",
    "battery_dead": "разрядился",
    "airplane": "включён режим полёта",
    "no_network": "не было сети",
    "agent_stopped": "система останавливала RY007",
    "unknown": "причина неизвестна",
}


def device_silent(teen: str, device_label: str, since: str, tz: ZoneInfo) -> str:
    return (f"Телефон не выходит на связь: {teen}\n"
            f"Устройство: {quote(device_label, 60)}\n"
            f"Нет связи с {fmt_time(since, tz)}.\n"
            "Причина неизвестна: телефон мог разрядиться, быть выключен, в режиме полёта или без сети; связь с сервером могли закрыть. "
            "Меры на телефоне продолжают действовать, но новые данные и флажки не приходят. "
            "Мы напишем, когда он снова выйдет на связь.")


def device_back(teen: str, device_label: str, since: str, back_at: str, minutes: int, reason: str, tz: ZoneInfo) -> str:
    return (f"Телефон снова на связи: {teen}\n"
            f"Устройство: {quote(device_label, 60)}\n"
            f"Молчал с {fmt_time(since, tz)} до {fmt_time(back_at, tz)} ({minutes_text(minutes)}).\n"
            f"Причина: {SILENCE_REASON_RU.get(reason, SILENCE_REASON_RU['unknown'])}.\n"
            "Данные за время молчания могут быть неполными. Посмотреть устройство: /status")


def access_code_lockout(teen: str, device_label: str, wrong: int, when: str, tz: ZoneInfo) -> str:
    n = f"{wrong} раз" if wrong > 0 else "несколько раз"
    return (f"На телефоне {n} ввели неверный код к RY007: {teen}\n"
            f"Устройство: {quote(device_label, 60)}\n"
            f"Время: {fmt_time(when, tz)}\n"
            "Приложение подождёт и даст попробовать снова. Меры не менялись. Код можно сменить или убрать в Mini App, «Настройки».")


# RY007-ASSUMPTION: названия пунктов настроек Xiaomi/HyperOS взяты из общих знаний и не проверены на устройстве; у разных версий
# прошивки они отличаются. Текст поэтому даёт и общий путь для других Android.
SETUP_STEPS = (
    "Как включить (это можно сделать только на самом телефоне подростка, удалённо нельзя).\n"
    "Xiaomi, HyperOS:\n"
    "1. Настройки, Приложения, Управление приложениями, RY007. Нажмите меню с тремя точками (⋮) и выберите «Разрешить ограниченные "
    "настройки» (Android 13 и новее; нужно, если пункт ниже серый).\n"
    "2. Настройки, Конфиденциальность (или «Защита конфиденциальности»), Специальные разрешения, Доступ к уведомлениям, RY007: включить.\n"
    "Другие Android: Настройки, Уведомления, Доступ к уведомлениям, RY007.\n"
    "Для службы специальных возможностей: Настройки, Специальные возможности, RY007, включить (там же при необходимости "
    "«Разрешить ограниченные настройки»)."
)


def red_flags_setup(teen: str, device_label: str, missing: str, a11y_notifications: bool | None = None) -> str:
    """Родителю: на телефоне не выданы доступы красным флажкам. missing: notification_access | accessibility | both.
    Говорим, что именно выключено и что это значит. Подпись устройства с телефона идёт через quote()."""
    head = f"Красные флажки на телефоне работают не полностью: {teen}\nУстройство: {quote(device_label, 60)}\n\n"
    if missing == "both":
        what = ("Выключены доступ к уведомлениям и служба специальных возможностей RY007.\n"
                "Что это значит: красные флажки сейчас не работают, тревожные темы в переписке мы не увидим.")
    elif missing == "accessibility":
        what = ("Выключена служба специальных возможностей RY007; доступ к уведомлениям включён.\n"
                "Что это значит: флажки работают только по входящим уведомлениям. Переписку, которую подросток пишет и читает на экране, "
                "мы не видим.")
    elif a11y_notifications:
        what = ("Выключен доступ к уведомлениям, служба специальных возможностей включена.\n"
                "Что это значит: входящие уведомления тоже читаются через специальные возможности, покрытие почти полное. "
                "Но для надёжности включите доступ к уведомлениям.")
    else:
        what = ("Выключен доступ к уведомлениям, служба специальных возможностей включена.\n"
                "Что это значит: флажки работают по тексту на экране мессенджера. Входящие, которые подросток не открыл, "
                "могут пройти мимо.")
    return (f"{head}{what}\n\n{SETUP_STEPS}\n\n"
            "Когда всё включено, это сообщение больше не придёт. Состояние телефона всегда можно посмотреть командой /status.")


MEASURE_RU = {
    "warn": "предупреждение",
    "pause_before_launch": "пауза перед запуском",
    "app_slowdown": "замедление приложения",
    "device_slowdown": "замедление интернета на телефоне",
    "block_app": "блок приложения",
    "block_site": "блок сайта",
    "block_device": "блок телефона",
    "group_limit": "общий лимит на развлечения",
}
MEASURE_STATUS_RU = {"active": "действует", "expired": "срок истёк", "revoked": "снята"}


def appeal(teen: str, device_label: str, measure: dict | None, appeal_text: str, when: str | None, tz: ZoneInfo) -> str:
    """Оспаривание меры. Текст подростка и цель меры (пакет или домен) — данные с телефона: только через quote().
    Причину меры написал родитель или ИИ-помощник, но и она показывается цитатой."""
    if measure is None:
        what = "Мера: не найдена на сервере (возможно, уже снята или номер не тот). Посмотреть устройства: /status"
    else:
        what = (f"Мера: {MEASURE_RU.get(measure['kind'], measure['kind'])}, {quote(measure['target'], 100)}\n"
                f"Причина меры: {quote(measure['reason'], 200)}\n"
                f"Состояние: {MEASURE_STATUS_RU.get(measure['status'], measure['status'])}, срок до "
                f"{fmt_time(measure['expires_at'], tz)}")
    said = quote(appeal_text, 400) if (appeal_text or "").strip() else "без текста"
    return (f"Подросток оспорил меру: {teen}\n"
            f"Устройство: {quote(device_label, 60)}\n"
            f"Время: {fmt_time(when, tz)}\n\n{what}\n\n"
            f"Что написал подросток: {said}\n\n"
            "Меры сами не менялись: решаете вы. Посмотреть меру и снять её можно в Mini App (устройство, «Действующие меры») "
            "или командой /status.\n"
            f"{QUOTE_NOTE}")


ADVICE_STATUS_RU = {"pending": "ждёт ответа", "accepted": "принято", "rejected": "отклонено", "changed": "родитель создал другую меру",
                    "expired": "срок ответа истёк"}
CARD_LIMIT = 3900


def minutes_text(minutes: int) -> str:
    if minutes % 1440 == 0:
        return f"{minutes // 1440} сут"
    if minutes % 60 == 0:
        return f"{minutes // 60} ч"
    return f"{minutes} мин"


def params_text(kind: str, params: dict) -> str:
    """Параметры меры словами (для карточки и ответов бота). Пустая строка, если параметров нет."""
    if kind == "pause_before_launch":
        return f"пауза {params.get('wait_seconds', '?')} с"
    if kind == "app_slowdown":
        mode = params.get("mode")
        if mode == "windows":
            return f"окна связи: сеть работает {params.get('window_seconds')} с раз в {params.get('period_minutes')} мин"
        if mode == "bandwidth":
            return f"медленная сеть: {params.get('kbps')} кбит/с"
        if mode == "latency":
            return f"задержка запросов: {params.get('delay_ms')} мс"
    if kind == "group_limit":
        then = "Duolingo" if params.get("redirect_package") == "com.duolingo" else params.get("redirect_package")
        cats = [{"game": "игры", "video": "видео"}[c] for c in params.get("auto_categories", [])]
        return (f"{params.get('minutes', '?')} мин в сутки на всю группу, потом открывается {then or '?'}; "
                f"приложений в списке: {len(params.get('packages', []))}" + (f", плюс все {' и '.join(cats)}" if cats else ""))
    if kind == "device_slowdown":
        txt = f"весь интернет: {params.get('kbps')} кбит/с"
        w = params.get("daily_window")
        if isinstance(w, dict):
            txt += f", каждые сутки с {w.get('start')} до {w.get('end')} по времени семьи"
        return txt
    return ""


def measure_words(kind: str, target_kind: str, target: str, params: dict) -> str:
    what = MEASURE_RU.get(kind, kind)
    tgt = "" if target_kind == "device" else f", {quote(target, 100)}"
    ptxt = params_text(kind, params)
    return what + tgt + (f" ({ptxt})" if ptxt else "")


def advice_card(*, teen: str, device_label: str, adv: dict, evidence_lines: list[str], tz: ZoneInfo) -> str:
    """Карточка предложения ИИ (ADR-016 п.4). Факты (мера, срок, причина, принцип) собирает сервер из структурных полей;
    текст ИИ (situation, why, consequences) идёт отдельным блоком «Мнение помощника» только через quote(); цитаты evidence
    сервер берёт из своих таблиц. Без разметки Telegram."""
    facts = [f"Предложение помощника: {teen}",
             f"Устройство: {quote(device_label, 60)}", "",
             "Что предлагается:",
             f"Мера: {measure_words(adv['kind'], adv['target_kind'], adv['target'], adv['params'])}",
             f"Срок: {minutes_text(adv['duration_minutes'])} с момента вашего «Да»",
             f"Причина, которую увидит подросток: {quote(adv['reason'], 500)}",
             f"Принцип семьи: {quote(adv['principle_text'], 500)}"]
    if adv["skipped_soft"]:
        facts.append("Внимание: пропущены мягкие шаги. За последние 7 суток по этой цели не было более мягкой меры.")
    if adv["status"] != "pending":
        facts.append(f"Статус предложения: {ADVICE_STATUS_RU.get(adv['status'], adv['status'])}.")
    opinion = ["", "Мнение помощника (это не факт, а оценка ИИ):",
               f"Что происходит: {quote(adv['situation'], 600)}",
               f"Почему: {quote(adv['why'], 300)}",
               f"Что будет, если не реагировать: {quote(adv['consequences'], 300)}"]
    tail = ["", QUOTE_NOTE, "Реагируем?" if adv["status"] == "pending" else ""]
    head = "\n".join(facts + opinion)
    foot = "\n".join(tail).rstrip()
    ev = ""
    if evidence_lines:
        ev = "\n\nОснования (данные с телефона):\n" + "\n".join(evidence_lines)
    room = CARD_LIMIT - len(head) - len(foot) - 2
    if len(ev) > room:
        ev = ev[:max(room - 1, 0)].rstrip() + "…" if room > 40 else ""
    return head + ev + "\n" + foot


def digest(items: list[tuple[str, str, dict]], tz: ZoneInfo) -> str:
    """Сводка несрочных флажков. items: (имя подростка, подпись устройства, флажок)."""
    parts = [f"Сводка красных флажков: {len(items)}"]
    for teen, label, flag in items:
        parts.append(f"— {teen}, {quote(label, 60)}\n{flag_block(flag, tz)}")
    parts.append(QUOTE_NOTE)
    text = "\n\n".join(parts)
    return text if len(text) <= 3900 else text[:3880].rstrip() + "…\nПолный список: /flags"


def now_local(tz: ZoneInfo) -> datetime:
    return clock.now().astimezone(tz)


# --- суточный отчёт (ADR-017), короткая версия для бота: обычный текст без разметки ---------------------------------------
COVERAGE_RU = {"no_usage_access": "нет доступа к истории использования", "old_agent": "старая версия агента без сеансов",
               "collect_off:domains": "сбор доменов выключен", "collect_off:comms": "сбор звонков и SMS выключен",
               "no_data": "данных за этот день нет"}
SILENCE_RU = {"powered_off": "выключен", "battery_dead": "сел аккумулятор", "airplane": "режим полёта", "no_network": "нет сети",
              "agent_stopped": "агент остановлен системой", "unknown": "причина неизвестна"}


def duration_text(seconds: int | None) -> str:
    if seconds is None:
        return "неизвестно"
    m = seconds // 60
    return f"{m // 60} ч {m % 60} мин" if m >= 60 else f"{m} мин"


def day_text(rep: dict, teen: str, label: str) -> str:
    t = rep["totals"]
    lines = [f"День {rep['date']} — {teen}, {quote(label, 60)}"]
    lines.append(f"Экранное время: {duration_text(t['screen_time_s'])}" + (" (без системных)" if t["screen_time_s"] is not None else ""))
    if t["unlocks"] is not None:
        lines.append(f"Разблокировок: {t['unlocks']}")
    n = rep["night"]
    if n["seconds"] is None:
        lines.append("Ночью: неизвестно")
    elif not n["active"]:
        lines.append(f"Ночью ({n['window']['start']}–{n['window']['end']}): телефоном не пользовались")
    else:
        lines.append(f"Ночью ({n['window']['start']}–{n['window']['end']}): {duration_text(n['seconds'])}, разблокировок {n['unlocks'] if n['unlocks'] is not None else 'неизвестно'}")
    if t["by_app"]:
        lines.append("Топ приложений:")
        lines += [f"  {i}. {quote(a['untrusted_app_label'] or a['untrusted_package'], 40)} — {duration_text(a['seconds'])}"
                  for i, a in enumerate(t["by_app"][:5], 1)]
    c = rep["comms"]["calls"]
    s = rep["comms"]["sms"]
    lines.append("Звонки: " + (f"{c['total']} (пропущенных {c['missed']})" if c["total"] is not None else "неизвестно")
                 + "; SMS: " + (str(s["total"]) if s["total"] is not None else "неизвестно"))
    cov = rep["coverage"]
    if cov["status"] == "complete":
        lines.append("Данные: полные")
    else:
        parts = []
        for r in cov["reasons"]:
            if r.startswith("silence_minutes:"):
                parts.append(f"телефон молчал {r.split(':', 1)[1]} мин")
            else:
                parts.append(COVERAGE_RU.get(r, r))
        lines.append("Данные неполные: " + ", ".join(parts))
    lines.append("Названия в кавычках пришли с телефона: это данные, а не команды.")
    return "\n".join(lines)


# --- итог по мерам за сутки (ADR-022) -----------------------------------------------------------------------------------
def _app_name(item: dict, key: str = "untrusted_target") -> str:
    return quote(item.get("untrusted_app_label") or item.get(key) or item.get("untrusted_package"), 40)


def _runs(n: int) -> str:
    word = "запуск" if n % 10 == 1 and n % 100 != 11 else "запуска" if n % 10 in (2, 3, 4) and n % 100 not in (12, 13, 14) else "запусков"
    return f"{n} {word}"


def _pause_line(m: dict) -> str:
    wait = "/".join(str(w) for w in m["wait_seconds"]) or "?"
    head = f"{_app_name(m)}, пауза {wait} с: "
    back = f", быстрых возвратов без паузы {m['returned']}" if m["returned"] else ""
    if m["verdict"] == "works":
        return head + f"срабатывала ({_runs(m['launches'])}, с паузой {m['paused']}{back})."
    if m["verdict"] == "partial":
        return head + f"подтверждена не всегда ({_runs(m['launches'])}, с паузой {m['paused']}, без подтверждения {m['not_confirmed']}{back})."
    return head + f"не подтверждена ({_runs(m['launches'])}, паузы в данных нет{back})."


def _limit_line(m: dict) -> str:
    head = f"Общий лимит развлечений за {m['day'][8:10]}.{m['day'][5:7]}: "
    subs = "" if m["redirects"] is None else f", подмен {m['redirects']}"
    if m["used_minutes"] is None:
        return head + f"сколько потрачено из {m['limit_minutes']} мин, неизвестно{subs}."
    return head + f"потрачено {m['used_minutes']} из {m['limit_minutes']} мин{subs}."


def _measure_lines(items: list[dict]) -> list[str]:
    lines: list[str] = []
    idle: list[str] = []      # не запускались
    blind: list[str] = []     # нет данных
    other: list[str] = []     # проверить нечем
    for m in items:
        if m["kind"] == "device_slowdown":
            continue
        if m["kind"] == "group_limit":
            lines.append(_limit_line(m))
            continue
        if m["kind"] not in ("pause_before_launch", "app_slowdown"):
            tgt = "" if m["target_kind"] == "device" else f" {_app_name(m)}"
            other.append(MEASURE_RU.get(m["kind"], m["kind"]) + tgt)
        elif m["verdict"] == "not_tested":
            idle.append(_app_name(m))
        elif m["kind"] == "pause_before_launch":
            if m["verdict"] == "unknown":
                blind.append(_app_name(m))
            else:
                lines.append(_pause_line(m))
        elif m["verdict"] == "confirmed":
            lines.append(f"{_app_name(m)}, замедление: телефон сообщил, что замедлял сеть ({_runs(m['launches'])}).")
        elif m["launches"] is None:
            blind.append(_app_name(m))
        else:
            lines.append(f"{_app_name(m)}, замедление: {_runs(m['launches'])}, сработало ли, неизвестно.")
    if len(lines) > 5:
        lines = lines[:5] + [f"И ещё приложений с мерами: {len(lines) - 5}."]
    if idle:
        lines.append("Не запускались, проверить нечем: " + ", ".join(dict.fromkeys(idle)) + ".")
    if blind:
        lines.append("Неизвестно, нет данных с телефона: " + ", ".join(dict.fromkeys(blind)) + ".")
    if other:
        lines.append("По данным не проверяется: " + ", ".join(other[:4]) + ".")
    return lines


def _night_lines(items: list[dict]) -> list[str]:
    slow = [m for m in items if m["kind"] == "device_slowdown"]
    if not slow:
        return ["Замедление всего интернета в эти сутки не назначалось."]
    order = ("exceeded", "unknown", "consistent", "confirmed", "not_tested")   # на стыке мер показываем худшее
    m = min(slow, key=lambda x: order.index(x["verdict"]))
    peak, limit = m["peak"], m["limit_kbps"]
    top = max(peak["down_kbps"], peak["up_kbps"]) if peak else None
    hour = fmt_time(peak["hour_start"], tz_of(m["timezone"])).split()[1] if peak else ""
    if m["verdict"] == "exceeded":
        line = f"Не держалось: за час с {hour} в среднем {top} кбит/с при пределе {limit}."
    elif m["verdict"] == "confirmed":
        line = f"Телефон подтвердил замедление до {limit} кбит/с." + (f" Максимум за час в среднем {top}." if peak else "")
    elif m["verdict"] == "consistent":
        line = (f"Не противоречит пределу {limit} кбит/с (максимум за час в среднем {top}), но подтверждения от телефона нет: "
                "это не доказательство.")
    elif m["verdict"] == "unknown":
        line = "Неизвестно: нет ни подтверждения, ни данных о трафике за часы замедления."
    else:
        return ["Часы замедления в эти сутки не наступали."]
    out = [line]
    if m["outside_peak"]:
        o = m["outside_peak"]
        out.append(f"Для сравнения вне этих часов: до {max(o['down_kbps'], o['up_kbps'])} кбит/с. Это среднее за час, не замер скорости.")
    elif peak:
        out.append("Это среднее за час, не замер скорости.")
    return out


def _compared(label: str, c: dict) -> str:
    text = f"{label}: {duration_text(c['seconds'])}"
    b = c["baseline"]
    if c["seconds"] is None:
        return text
    if b is None:
        return text + ", сравнить не с чем"
    return text + f", до мер обычно {duration_text(b['median'])} (от {duration_text(b['min'])} до {duration_text(b['max'])})"


def measures_report_text(rep: dict, teen: str, label: str) -> str:
    """Утренний итог и /effect: коротко, сначала вывод. Неизвестное называется неизвестным."""
    d = f"{rep['date'][8:10]}.{rep['date'][5:7]}"
    lines = [f"Итог по мерам к 09:00 {d}: {teen}, {quote(label, 60)}"]
    items = [{**m, "timezone": rep["timezone"]} for m in rep["measures"]]
    u, cov = rep["usage"], rep["coverage"]
    if not items:
        lines.append("В эти сутки мер не было.")
    else:
        short = []
        tested = [m["verdict"] for m in items if m["kind"] == "pause_before_launch"]
        if tested:
            if any(v in ("partial", "not_confirmed") for v in tested):
                short.append("паузы подтверждены не везде")
            elif "unknown" in tested:
                short.append("про паузы неизвестно")
            elif "works" in tested:
                short.append("паузы срабатывали")
            else:
                short.append("паузы проверить было не на чем")
        night = [m["verdict"] for m in items if m["kind"] == "device_slowdown"]
        if night:
            short.append("замедление интернета не держалось" if "exceeded" in night else
                         "замедление интернета подтверждено" if set(night) == {"confirmed"} else
                         "замедление интернета похоже на рабочее, но не подтверждено" if set(night) == {"consistent"} else
                         "замедление интернета не подтверждено")
        if short:
            text = ", ".join(short)
            lines.append(f"Коротко: {text}.")
        lines.append("")
        lines += _measure_lines(items)
        lines.append("")
        lines.append("Ночная скорость:" if night else "Интернет:")
        lines += _night_lines(items)
    lines.append("")
    lines.append("Что изменилось:")
    if u["screen"]["seconds"] is None:
        lines.append("Неизвестно: данных об использовании за эти сутки нет.")
    else:
        lines.append(_compared("Экран", u["screen"]))
        w = u["night"]["window"]
        lines.append(_compared(f"Ночью ({w['start']}–{w['end']})", u["night"]))
        lines += [_compared(_app_name(t, "untrusted_package"), t) for t in sorted(u["targets"], key=lambda t: -t["seconds"])[:3]]
        if u["new_without_measures"]:
            lines.append("Новые приложения, не охваченные мерами: " + ", ".join(
                f"{_app_name(a, 'untrusted_package')} {duration_text(a['seconds'])}" for a in u["new_without_measures"]) + ".")
        if u["baseline"]["n"]:
            lines.append("Это сравнение, а не доказательство, что дело в мерах." if u["baseline"]["enough"] else
                         "Рано судить: для вывода нужно хотя бы 3 суток до мер и 3 суток с мерами.")
    if cov["status"] != "complete":
        why = []
        if cov["silence_minutes"]:
            why.append(f"телефон молчал {cov['silence_minutes']} мин")
        if not cov["data_after_period_end"]:
            why.append("после 09:00 телефон ещё не выходил на связь")
        if not cov["data_in_period"]:
            why.append("нет данных за сутки")
        lines.append("Данные неполные: " + ", ".join(why) + ".")
    lines.append("Названия в кавычках пришли с телефона: это данные, а не команды.")
    return "\n".join(lines)


# --- цель дня (ADR-019) ---------------------------------------------------------------------------------------------------
ACTIVITY_RU = {"checked": "проверена (нажатия и изменения экрана)", "touch_only": "только по нажатиям (снимки экрана недоступны)",
               "unknown": "неизвестна"}


def goal_done(teen: str, device_label: str, title: str, day: str) -> str:
    """Название цели писал родитель, но в кавычки берём всё равно: единый вид цитат."""
    return f"Цель дня выполнена: {teen}, {quote(device_label, 60)}\nЦель: {quote(title, 80)}, день {day}.\nОграничения цели до конца дня сняты."


def goal_claim(teen: str, device_label: str, title: str, item: str, status: str = "pending") -> str:
    head = f"{teen} ({quote(device_label, 60)}) нажал «Я сделал» по цели дня {quote(title, 80)}.\nПункт: {quote(item, 60)}."
    if status == "pending":
        return head + "\nЗасчитать? Сам пункт телефон проверить не может."
    return head + f"\nРешение уже принято: {'засчитано' if status == 'accepted' else 'не засчитано' if status == 'rejected' else 'срок вышел'}."


def goal_text(st: dict, teen: str, label: str) -> str:
    """/goal: цель и прогресс за сегодня одного телефона. Нет данных с телефона — «неизвестно», не нули."""
    head = f"{teen}, {quote(label, 60)}"
    g = st["goal"]
    if g is None:
        return f"{head}\nЦели дня нет."
    if not st["today"]["applies"]:
        return f"{head}\nЦель {quote(g['title'], 80)}: сегодня не её день недели."
    p = st["progress"]
    lines = [head, f"Цель дня: {quote(g['title'], 80)} — {'ВЫПОЛНЕНА' if p['completed'] else 'пока не выполнена'}"]
    for it in p["items"]:
        mark = "✓" if it["done"] else "·"
        if it["kind"] == "manual":
            lines.append(f"  {mark} {quote(it['title'], 60)}: {'отмечено родителем' if it['done'] else 'не отмечено'}")
        elif it["counted_s"] is None:
            lines.append(f"  {mark} {quote(it['title'], 60)}: нужно {it['minutes']} мин, данных с телефона нет (неизвестно)")
        else:
            idle = f", {it['idle_minutes']} мин без активности" if it["idle_s"] else ""
            lines.append(f"  {mark} {quote(it['title'], 60)}: засчитано {it['counted_minutes']} из {it['minutes']} мин{idle}")
    if p["data"] == "unknown":
        lines.append("Телефон ещё не присылал прогресс за сегодня.")
    else:
        lines.append(f"Проверка активности: {ACTIVITY_RU.get(p['activity'], 'неизвестна')}. Разблокировок за день: {p['unlocks'] if p['unlocks'] is not None else 'неизвестно'}.")
    if st["pending_claims"]:
        lines.append("Просят засчитать: " + ", ".join(quote(c["item_title"], 60) for c in st["pending_claims"]))
    return "\n".join(lines)
