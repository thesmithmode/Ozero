package ru.ozero.desktop.engines.gfvpn

/**
 * Current gfVPN desktop support status. The Android runtime cannot be loaded as a desktop engine.
 */
object GfVpnDesktopRuntimeSupport {
    const val AVAILABLE: Boolean = false

    const val REASON: String =
        "gfVPN desktop runtime is unavailable: the bundled SDK is Android ARM64 only and requires " +
            "Android service/ParcelFileDescriptor TUN integration"

    fun requireAvailable(): Nothing = throw UnsupportedOperationException(REASON)
}
