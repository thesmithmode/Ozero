package ru.ozero.desktop.engines.urnetwork

/**
 * Portable, non-secret URnetwork preferences for the desktop SDK adapter.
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

enum class UrnetworkDesktopCapabilityState { HOST_RUNTIME_AVAILABLE }

/**
 * Desktop capability contract for the authenticated SDK host runtime.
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
        get() = state == UrnetworkDesktopCapabilityState.HOST_RUNTIME_AVAILABLE

    val runtimeAvailable: Boolean
        get() = state == UrnetworkDesktopCapabilityState.HOST_RUNTIME_AVAILABLE &&
            UrnetworkDesktopHostAdapter.isSupportedPlatform()

    val canConnect: Boolean
        get() = runtimeAvailable

    override fun toString(): String =
        "UrnetworkDesktopCapability(state=$state, preferencesModelAvailable=true, " +
            "profileImportAvailable=false, runtimeBuildStageAvailable=$runtimeBuildStageAvailable, " +
            "runtimeAvailable=$runtimeAvailable, canConnect=$canConnect)"

    companion object {
        val HOST_RUNTIME = UrnetworkDesktopCapability(
            state = UrnetworkDesktopCapabilityState.HOST_RUNTIME_AVAILABLE,
            reason = UrnetworkDesktopAvailability.diagnose(configJson = null).message,
        )

        val UNSUPPORTED = HOST_RUNTIME
    }
}
