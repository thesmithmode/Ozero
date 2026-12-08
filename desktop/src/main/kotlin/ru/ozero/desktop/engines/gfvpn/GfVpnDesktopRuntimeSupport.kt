package ru.ozero.desktop.engines.gfvpn

/**
 * Current gfVPN desktop support status. The Android runtime cannot be loaded as a desktop engine.
 */
object GfVpnDesktopRuntimeSupport {
    const val AVAILABLE: Boolean = false

    const val REASON: String =
        "gfVPN desktop runtime is unavailable: the bundled SDK is Android-only (DEX plus Android ARM64 " +
            "libgojni.so); no vendor-supported Windows x64 or Linux x64 runtime/API provides session " +
            "start/stop and network, DNS, and CAPTCHA callbacks"

    const val USER_NOTICE =
        "gfVPN недоступен на Windows и Linux: поставляемый runtime работает только на Android. " +
            "Во вкладке «Серверы» показан встроенный статичный список ID из Android-каталога; он не обновляется " +
            "и не проверяет доступность серверов, а выбор не запускает VPN."

    fun requireAvailable(): Nothing = throw UnsupportedOperationException(REASON)
}
