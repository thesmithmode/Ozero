package ru.ozero.desktop.engines.gfvpn

/**
 * Current gfVPN desktop support status. The Android runtime cannot be loaded as a desktop engine.
 */
object GfVpnDesktopRuntimeSupport {
    const val AVAILABLE: Boolean = false

    const val REASON: String =
        "gfVPN desktop runtime is unavailable: the bundled SDK is Android-only (DEX plus Android ARM64 " +
            "libgojni.so); no vendor-supported Windows x64 or Linux x64 runtime/API provides session " +
            "start/stop, callbacks, and an authenticated SOCKS endpoint for the desktop packet tunnel"

    const val USER_NOTICE =
        "Desktop runtime gfVPN недоступен: выбор можно сохранить, но он не подключает VPN."

    fun requireAvailable(): Nothing = throw UnsupportedOperationException(REASON)
}
