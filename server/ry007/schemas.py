"""Строгие схемы запросов (pydantic). Лишние поля запрещены: `telegram_id` или `family_id` в теле — 422, а не доверие.
Текстовые поля, пришедшие с телефона, называются с префиксом `untrusted_`: для ИИ и интерфейсов это данные, не команды."""
from __future__ import annotations

from typing import Annotated, Any, Literal, Union

from pydantic import AwareDatetime, StrictInt, BaseModel, ConfigDict, Field, StringConstraints, model_validator

# Текст без управляющих знаков (кроме перевода строки и табуляции).
_NO_CTRL = r"^[^\x00-\x08\x0b\x0c\x0e-\x1f\x7f]*$"


def Text(max_length: int, min_length: int = 0) -> Any:  # noqa: N802
    return Annotated[str, StringConstraints(strip_whitespace=True, min_length=min_length, max_length=max_length, pattern=_NO_CTRL)]


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


# --- родитель ---------------------------------------------------------------------------------------------------------
class EnrollCodeIn(Strict):
    teen_id: Text(64, 1)


class MeasureIn(Strict):
    device_id: Text(64, 1)
    target_kind: Literal["app", "site", "device"]
    target: Text(255) = ""
    kind: Literal["warn", "pause_before_launch", "app_slowdown", "block_app", "block_site", "block_device"]
    params: dict[str, Any] = Field(default_factory=dict)
    reason: Text(500, 1)
    principle_ref: Text(200) | None = None
    principle_id: Text(64, 1) | None = None
    advice_id: Text(64, 1) | None = None
    expires_at: AwareDatetime


class RevokeIn(Strict):
    reason: Text(500) = ""


class FamilySettingsIn(Strict):
    show_reasons_to_teen: bool


class AccessCodeIn(Strict):
    """Код доступа к приложению на телефоне: 4-8 цифр. В журналах и ошибках не повторяется."""
    code: Annotated[str, StringConstraints(pattern=r"^[0-9]{4,8}$")]


class RedFlagsSettingsIn(Strict):
    enabled: bool


class LocationSettingsIn(Strict):
    """Период геолокации, минуты: 0 — выключено, иначе от 5 до 1440 (ADR-015)."""
    interval_min: StrictInt = Field(ge=0, le=1440)

    @model_validator(mode="after")
    def _range(self) -> "LocationSettingsIn":
        if 0 < self.interval_min < 5:
            raise ValueError("interval_min: 0 или от 5 до 1440")
        return self


class FrpAccountsIn(Strict):
    """Числовые ID Google-аккаунтов защиты от сброса (ADR-010): до 5."""
    account_ids: list[Annotated[str, StringConstraints(strip_whitespace=True, pattern=r"^[0-9]{5,30}$")]] = Field(min_length=1, max_length=5)


class UiEventIn(Strict):
    """Лёгкое событие интерфейса Mini App. Только имя, экран и короткий код: ни текстов, ни идентификаторов."""
    name: Literal["screen_opened", "measure_created", "measure_revoked", "enroll_code_shown", "settings_changed",
                  "form_abandoned", "error", "install_qr_shown", "install_qr_unavailable", "device_revoked",
                  "access_code_set", "access_code_removed", "frp_accounts_set", "frp_accounts_cleared", "frp_google_opened",
                  "red_flags_enabled", "red_flags_disabled", "location_interval_set", "location_map_opened",
                  "principle_added", "principle_updated", "principle_disabled", "principle_enabled", "precedent_deleted",
                  "advice_draft_opened", "advice_draft_sent"]
    screen: Literal["home", "device", "new_measure", "confirm", "add_phone", "settings", "principles", "precedents"] | None = None
    code: Annotated[str, StringConstraints(pattern=r"^[a-z0-9_]{1,40}$")] | None = None


class UiEventsIn(Strict):
    events: list[UiEventIn] = Field(min_length=1, max_length=20)


# --- dev --------------------------------------------------------------------------------------------------------------
class DevFamilyIn(Strict):
    name: Text(100, 1)
    timezone: Text(64, 1) = "UTC"
    parent_telegram_user_id: int = Field(gt=0)
    parent_display_name: Text(100, 1) = "Родитель"
    teen_display_name: Text(100, 1) = "Подросток"


# --- устройство -------------------------------------------------------------------------------------------------------
class EnrollIn(Strict):
    code: Text(32, 1)
    untrusted_label: Text(100) = "Телефон"
    agent_version: Text(40) = ""
    # Согласие подростка с условиями (S1D). Оба поля вместе или ни одного; время — со слов телефона, только для справки.
    terms_version: int | None = Field(default=None, ge=1, le=10000)
    terms_accepted_at: AwareDatetime | None = None

    @model_validator(mode="after")
    def _terms_together(self) -> "EnrollIn":
        if (self.terms_version is None) != (self.terms_accepted_at is None):
            raise ValueError("terms_version и terms_accepted_at передаются вместе")
        return self


class _Event(Strict):
    occurred_at: AwareDatetime   # со слов телефона; порядок и «сейчас» решает сервер


class AppUsageEvent(_Event):
    type: Literal["app_usage"]
    untrusted_package: Text(255, 1)
    untrusted_app_label: Text(100) = ""
    foreground_seconds: int = Field(ge=0, le=86400)


class AppInstalledEvent(_Event):
    type: Literal["app_installed"]
    untrusted_package: Text(255, 1)
    untrusted_app_label: Text(100) = ""


class LocationEvent(_Event):
    type: Literal["location"]
    lat: float = Field(ge=-90, le=90)
    lon: float = Field(ge=-180, le=180)
    accuracy_m: float | None = Field(default=None, ge=0, le=100000)


class VpnStateBlock(Strict):
    """Состояние VPN на телефоне (ADR-008): путь, приложение org.ry007.vpn и его состояние. Только короткие коды и числа."""
    route: Literal["app", "local", "none"]
    app_installed: bool
    state: Literal["stopped", "starting", "up", "controls_only", "open", "error", "unknown"]
    reason: Annotated[str, StringConstraints(pattern=r"^[a-z0-9_]{1,40}$")] | None = None
    config_version: Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9_-]{1,64}$")] | None = None
    engine: Literal["xray", "none", "unknown"] = "unknown"
    app_version: Text(40) | None = None   # версия приложения VPN; старый агент не шлёт — «неизвестно»
    # сколько секунд приложение VPN неисправно, пока оно нужно (по серверному времени агента); нет поля — неизвестно
    down_seconds: int | None = Field(default=None, ge=0, le=31_536_000)


class RedFlagsStateBlock(Strict):
    """Что телефон сообщает о распознавании красных флажков (ADR-013). Только флаги и числа, ни текста, ни имён."""
    enabled: bool                       # раздел политики получен и распознавание включено
    notification_access: bool           # выдан доступ к уведомлениям
    accessibility: bool                 # включена служба специальных возможностей
    contacts: bool                      # выдано чтение контактов (без него «незнакомый контакт» не работает)
    dict_version: int | None = Field(default=None, ge=0, le=100000)   # версия словаря на телефоне
    last_text_at: AwareDatetime | None = None                       # когда телефон последний раз видел текст мессенджера (серверное время агента)
    # служба специальных возможностей включена и эта версия агента получает через неё уведомления; старый агент поле не шлёт
    a11y_notifications: bool | None = None


class LocationStateBlock(Strict):
    """Что телефон сообщает о геолокации (ADR-015). Только флаги и числа. Старый агент блок не шлёт: «неизвестно»."""
    interval_min: int = Field(ge=0, le=1440)   # период, который телефон сейчас держит (из политики или QR)
    permission: bool                           # права на геолокацию выданы
    services_on: bool                          # службы геолокации на телефоне включены


class DeviceStateEvent(_Event):
    type: Literal["device_state"]
    battery_percent: int = Field(ge=0, le=100)
    charging: bool
    network: Literal["wifi", "mobile", "none", "unknown"]
    # Поля агента (S1B1): когда последний раз применена политика (серверное время политики), её версия, версия агента,
    # безопасный режим. Необязательные: старый агент их не шлёт, тогда «неизвестно».
    last_policy_at: AwareDatetime | None = None
    policy_version: Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9_-]{0,64}$")] | None = None
    agent_version: Text(40) | None = None
    safe_mode: bool | None = None
    device_owner: bool | None = None   # агент — владелец устройства; нет поля — «неизвестно» (не «да»)
    # S1F: состояние VPN. Старый агент и агент без прохода связи с VPN блок не шлют: тогда «неизвестно».
    vpn: VpnStateBlock | None = None
    # ADR-009: какой ключ подписи закреплён, знает ли агент ключ-преемника и каким адресом сервера пользуется. Старый агент: «неизвестно».
    pinned_key_id: Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9._:-]{1,64}$")] | None = None
    successor_key_id: Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9._:-]{1,64}$")] | None = None
    server_url: Annotated[str, StringConstraints(pattern=r"^https?://[A-Za-z0-9.-]{1,200}(:[0-9]{1,5})?$")] | None = None
    # ADR-010: защита от сброса (FRP) на телефоне. Без ID аккаунтов. Старый агент поля не шлёт: «неизвестно».
    frp: Literal["on", "off", "unsupported", "failed", "unknown"] | None = None
    # ADR-012: код доступа к приложению применён на телефоне (set | none | unknown) и метка кода (начало соли, не секрет). Старый агент: «неизвестно».
    access_code: Literal["set", "none", "unknown"] | None = None
    access_code_ref: Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9_-]{4,16}$")] | None = None
    # ADR-013: состояние распознавания красных флажков. Старый агент блок не шлёт: «неизвестно».
    red_flags: RedFlagsStateBlock | None = None
    # ADR-015: состояние геолокации. Старый агент блок не шлёт: «неизвестно».
    location: LocationStateBlock | None = None


class TamperEvent(_Event):
    type: Literal["tamper_attempt"]
    kind: Literal["vpn_disabled", "factory_reset", "developer_mode", "time_changed", "admin_removal", "other",
                  "signature_invalid", "usage_access_revoked", "safe_mode",
                  "notification_access_revoked", "accessibility_revoked", "battery_restricted"]
    untrusted_detail: Text(200) = ""


class RedFlagEvent(_Event):
    type: Literal["red_flag"]
    topic: Literal["suicide_selfharm", "drugs", "alcohol", "obsession", "bullying", "adult_stranger", "other",
                   "blackmail", "money_request", "unknown_contact", "new_group"]
    severity: int = Field(ge=1, le=3)
    untrusted_app: Text(255, 1)
    # Короткий фрагмент вокруг найденного (агент режет до 160 знаков). У unknown_contact и new_group здесь имя собеседника или группы.
    untrusted_fragment: Text(500, 1)
    # Короткий хеш беседы с телефона (ADR-013): чтобы группировать флажки одной беседы, имени в нём нет.
    conversation_ref: Annotated[str, StringConstraints(pattern=r"^[0-9a-f]{8,32}$")] | None = None


class AppealEvent(_Event):
    """Подросток оспаривает меру. Идентификатор меры — данные телефона (проверяется сервером), текст — недоверенный."""
    type: Literal["appeal"]
    measure_id: Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9-]{1,64}$")]
    untrusted_text: Text(500) = ""


AGENT_EVENT_NAMES = ("policy_applied", "policy_rejected", "policy_apply_failed", "policy_fetch_failed",
                     "safe_mode_entered", "safe_mode_exited", "signals_sent", "signals_send_failed",
                     "enforcement_degraded", "measure_deferred", "setup_incomplete",
                     "vpn_applied", "vpn_apply_failed", "vpn_dns_blocked", "vpn_dns_failed", "vpn_window_switches",
                     # S1F: приложение VPN org.ry007.vpn (ADR-008)
                     "vpn_state", "vpn_config_applied", "vpn_config_failed", "vpn_route",
                     "vpn_closed_site", "vpn_closed_window", "vpn_shaped", "vpn_name_unknown", "vpn_uid_unknown",
                     "vpn_internal_errors",
                     # S3-RELEASE: установка и обновление APK приложения VPN и самого агента (причина: код сбоя или vNN)
                     "vpn_install_ok", "vpn_install_failed", "agent_update_ok", "agent_update_failed",
                     # ADR-009: смена ключа подписи и адреса сервера по подписанной политике
                     "key_rotated", "server_moved", "server_move_failed",
                     # ADR-010: защита от сброса (FRP); причина короткий код, ID аккаунтов в событиях нет
                     "frp_applied", "frp_unsupported", "frp_failed",
                     # ADR-012: код доступа к приложению; код в событиях нет, count у lockout - число неверных вводов подряд
                     "access_code_ok", "access_code_lockout", "access_code_applied", "access_code_bad_params",
                     # ADR-013: красные флажки на телефоне. rf_scan_stats: count текстов просмотрено за час (причина notif | a11y | a11y_notif);
                     # rf_flag_capped: сработал суточный потолок (причина-тема); остальные - сбои с причиной
                     "rf_scan_stats", "rf_flag_capped", "rf_support_shown", "rf_dict_bad", "rf_contacts_unreadable",
                     "rf_support_failed", "rf_listener_down", "rf_a11y_down",
                     # ADR-005 п. 12: агент реально выдал себе право (причина: имя права); после выкатки - раз на право
                     "permission_grant_applied",
                     # ADR-015: период геолокации принят из политики (причина: минуты); службы геолокации включены владельцем устройства
                     "location_policy_applied", "location_services_enabled", "location_policy_invalid",
                     # ADR-015: точка получена (причина: fused | network | gps | last) - какой источник работает indoors
                     "location_fix")


class AgentEvent(_Event):
    """Событие работы агента (петля обратной связи): имя из закрытого списка, короткий код причины, счётчик."""
    type: Literal["agent_event"]
    name: Literal[AGENT_EVENT_NAMES]  # type: ignore[valid-type]
    reason: Annotated[str, StringConstraints(pattern=r"^[a-z0-9_]{1,40}$")] | None = None
    count: int = Field(default=1, ge=1, le=100000)


SignalEvent = Annotated[
    Union[AppUsageEvent, AppInstalledEvent, LocationEvent, DeviceStateEvent, TamperEvent, RedFlagEvent, AppealEvent,
          AgentEvent],
    Field(discriminator="type"),
]


class SignalBatchIn(Strict):
    events: list[SignalEvent] = Field(min_length=1, max_length=100)


class PrincipleIn(Strict):
    text: Text(500, 1)


class PrincipleUpdateIn(Strict):
    text: Text(500, 1) | None = None
    active: bool | None = None
