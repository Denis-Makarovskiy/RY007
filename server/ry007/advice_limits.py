"""Все числа ИИ-помощника этапа 2 в одном месте (ADR-016). RY007-ASSUMPTION: значения рекомендованы, владелец может их поменять."""
from __future__ import annotations

from datetime import timedelta

MAX_ACTIVE_PRINCIPLES = 20            # активных принципов на семью
PRINCIPLE_TEXT_MAX = 500
ADVICE_PER_DEVICE_PER_DAY = 3         # предложений в скользящие сутки на устройство
ADVICE_RATE_WINDOW = timedelta(hours=24)
ADVICE_TTL = timedelta(hours=24)      # срок ответа родителя
REJECT_COOLDOWN = timedelta(days=7)   # отклонённое не предлагать снова
SKIPPED_SOFT_LOOKBACK = timedelta(days=7)
WHY_WAIT = timedelta(minutes=10)      # бот ждёт одну фразу «почему» после ответа
MAX_EVIDENCE = 5
MAX_PRECEDENT_REFS = 3
LIST_LIMIT_MAX = 20
SITUATION_MAX = 600
WHY_MAX = 300
CONSEQUENCES_MAX = 300
REASON_MAX = 500
PARENT_REASON_MAX = 500
CLIENT_REF_MAX = 64
FORBIDDEN_KINDS = ("block_device", "device_slowdown", "group_limit")   # на весь телефон ИИ не предлагает: только родитель (ADR-021, 023)
LADDER_RANK = {"warn": 1, "pause_before_launch": 2, "app_slowdown": 3, "device_slowdown": 3, "block_app": 4, "block_site": 4, "block_device": 5, "group_limit": 4}
HARD_RANK = 4
# флажки здоровья (health.flags)
NOISY_WINDOW = timedelta(days=7)
NOISY_MIN_ADVICE = 5
NOISY_REJECTED_SHARE = 0.5
NOISY_EXPIRED_SHARE = 1 / 3
INVALID_HIGH_SHARE = 0.2
