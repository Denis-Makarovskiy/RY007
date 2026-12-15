"""Пакеты, которые всегда считаем системными в отчётах (ADR-017 п. 2). Флаг `system` из события агента действует дополнительно.

RY007-ASSUMPTION: список составлен из общих знаний об оболочках Xiaomi, Google и Samsung; на живых телефонах не сверен.
Системные сеансы не входят в «экранное время» и показываются отдельной строкой."""
from __future__ import annotations

SYSTEM_PACKAGES = frozenset({
    "com.miui.home", "com.mi.android.globallauncher", "com.google.android.apps.nexuslauncher", "com.sec.android.app.launcher",
    "com.android.launcher3", "com.google.android.permissioncontroller", "com.android.permissioncontroller",
    "com.google.android.packageinstaller", "com.android.packageinstaller", "com.android.systemui", "com.miui.securitycenter",
    "org.ry007.agent", "org.ry007.vpn",
})


def is_system(package: str | None, flag: object = False) -> bool:
    """Системное, если агент так пометил (`system=true`) или пакет в списке."""
    return flag is True or (package or "") in SYSTEM_PACKAGES
