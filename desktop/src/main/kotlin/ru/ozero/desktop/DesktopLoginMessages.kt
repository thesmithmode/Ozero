package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopAutoStartManager

internal const val LOGIN_ROLLBACK_FAILED = "Не удалось вернуть прежнюю настройку запуска при входе."

/** Only known registration outcomes can select a more specific message. IO errors may contain private paths. */
private val loginMessages = mapOf(
    DesktopAutoStartManager.PACKAGED_APP_REQUIRED to "desktop_login_package",
    DesktopAutoStartManager.UNSUPPORTED_PLATFORM to "desktop_login_platform",
    DesktopAutoStartManager.REGISTRATION_MISMATCH to "desktop_login_mismatch",
    DesktopAutoStartManager.WINDOWS_UNMANAGED to "desktop_login_windows",
    DesktopAutoStartManager.XDG_EXISTS to "desktop_login_xdg_exists",
    DesktopAutoStartManager.XDG_UNMANAGED to "desktop_login_xdg_unmanaged",
    DesktopAutoStartManager.ENTRY_CHANGED to "desktop_login_changed",
    DesktopAutoStartManager.RECOVERY_CHANGED to "desktop_login_changed_auto",
    DesktopAutoStartManager.INTENT_CHANGED to "desktop_login_intent",
    LOGIN_ROLLBACK_FAILED to "desktop_login_restore",
)

internal fun loginMessageKey(message: String?, fallback: String): String = message?.let(loginMessages::get) ?: fallback

internal fun DesktopAppState.setLoginNotice(notice: String?) {
    if (notice == null) {
        autoStartError = null
    } else {
        autoStartErrorMessage.setResource(loginMessageKey(notice, "desktop_login_enable"))
    }
}
