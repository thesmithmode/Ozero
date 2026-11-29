package ru.ozero.desktop.engines.urnetwork

/**
 * Portable, non-secret URnetwork preferences for a future desktop SDK adapter.
 * Credentials are deliberately excluded from this model.
 */
data class UrnetworkDesktopPreferences(
    val location: UrnetworkDesktopLocation = UrnetworkDesktopLocation.EMPTY,
    val window: UrnetworkDesktopWindow = UrnetworkDesktopWindow.AUTO,
    val fixedIpSize: Boolean = false,
    val allowDirect: Boolean = true,
    val provideControl: UrnetworkDesktopProvideControl = UrnetworkDesktopProvideControl.ALWAYS,
    val provideEnabled: Boolean = true,
    val provideNetwork: UrnetworkDesktopProvideNetwork = UrnetworkDesktopProvideNetwork.WIFI,
)

data class UrnetworkDesktopLocation(
    val countryCode: String? = null,
    val region: String? = null,
    val city: String? = null,
) {
    fun normalizedOrNull(): UrnetworkDesktopLocation? {
        val cc = countryCode?.trim()?.uppercase()?.takeIf { it.length == 2 && it.all(Char::isLetter) }
        val normalizedRegion = region?.trim()?.takeIf(String::isNotEmpty)
        val normalizedCity = city?.trim()?.takeIf(String::isNotEmpty)
        if (cc == null && normalizedRegion == null && normalizedCity == null) return null
        return UrnetworkDesktopLocation(cc, normalizedRegion, normalizedCity)
    }

    fun summary(): String = buildString {
        append(countryCode ?: "??")
        region?.takeIf(String::isNotEmpty)?.let { append('/').append(it) }
        city?.takeIf(String::isNotEmpty)?.let { append('/').append(it) }
    }

    companion object {
        val EMPTY = UrnetworkDesktopLocation()
    }
}

enum class UrnetworkDesktopWindow { AUTO, QUALITY, SPEED }

enum class UrnetworkDesktopProvideControl { AUTO, ALWAYS }

enum class UrnetworkDesktopProvideNetwork { WIFI, ALL }

/**
 * The checked-in SDK is Android-only. Keep this explicit until desktop SDK and tunnel support exist.
 */
data class UrnetworkDesktopCapability(
    val available: Boolean,
    val reason: String? = null,
) {
    companion object {
        val UNSUPPORTED = UrnetworkDesktopCapability(
            available = false,
            reason = "URnetwork desktop SDK and desktop tunnel adapter are unavailable",
        )
    }
}
