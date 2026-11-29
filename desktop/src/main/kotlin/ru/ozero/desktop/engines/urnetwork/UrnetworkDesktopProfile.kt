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

enum class UrnetworkDesktopCapabilityState { PREFERENCES_ONLY }

/**
 * Desktop capability contract. This package currently models non-secret preferences only:
 * it has no profile importer and no reproducible host-native runtime/build stage.
 */
data class UrnetworkDesktopCapability(
    val state: UrnetworkDesktopCapabilityState,
    val reason: String,
) {
    val preferencesModelAvailable: Boolean
        get() = true

    val profileImportAvailable: Boolean
        get() = false

    val runtimeBuildStageAvailable: Boolean
        get() = false

    val runtimeAvailable: Boolean
        get() = false

    val canConnect: Boolean
        get() = false

    override fun toString(): String =
        "UrnetworkDesktopCapability(state=$state, preferencesModelAvailable=true, " +
            "profileImportAvailable=false, runtimeBuildStageAvailable=false, " +
            "runtimeAvailable=false, canConnect=false)"

    companion object {
        val PREFERENCES_ONLY = UrnetworkDesktopCapability(
            state = UrnetworkDesktopCapabilityState.PREFERENCES_ONLY,
            reason = "The SDK cgo module resolves replacement dependencies from sibling paths without immutable commit pins; " +
                "Go 1.27.4 is declared, but Linux Zig and Windows MinGW toolchains lack exact version/checksum locks. " +
                "No desktop runtime or profile importer is staged.",
        )

        val UNSUPPORTED = PREFERENCES_ONLY
    }
}
