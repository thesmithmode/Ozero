package ru.ozero.desktop.engines.urnetwork

import org.json.JSONException
import org.json.JSONObject

/** Non-secret choice. Null in app preferences means leave the SDK's existing default untouched. */
data class UrnetworkDesktopPerformanceSettings(
    val window: UrnetworkDesktopWindow = UrnetworkDesktopWindow.AUTO,
    val fixedIpSize: Boolean = false,
    // The pinned SDK default does not expose the actual source IP to a provider.
    val allowDirect: Boolean = false,
) {
    init {
        require(!fixedIpSize || window != UrnetworkDesktopWindow.AUTO) {
            "Fixed exit-IP requires a fixed window mode"
        }
    }

    fun withWindow(value: UrnetworkDesktopWindow): UrnetworkDesktopPerformanceSettings =
        copy(window = value, fixedIpSize = fixedIpSize && value != UrnetworkDesktopWindow.AUTO)

    fun withFixedIp(enabled: Boolean): UrnetworkDesktopPerformanceSettings =
        copy(
            window = if (enabled && window == UrnetworkDesktopWindow.AUTO) UrnetworkDesktopWindow.QUALITY else window,
            fixedIpSize = enabled
        )

    fun encode(): String = JSONObject()
        .put("window", window.name)
        .put("fixedIpSize", fixedIpSize)
        .put("allowDirect", allowDirect)
        .toString()

    companion object {
        fun decode(encoded: String): UrnetworkDesktopPerformanceSettings {
            require(encoded.length <= 512)
            return try {
                val json = JSONObject(encoded)
                require(json.keySet() == setOf("window", "fixedIpSize", "allowDirect"))
                UrnetworkDesktopPerformanceSettings(
                    window = UrnetworkDesktopWindow.valueOf(requireNotNull(json.opt("window") as? String)),
                    fixedIpSize = requireNotNull(json.opt("fixedIpSize") as? Boolean),
                    allowDirect = requireNotNull(json.opt("allowDirect") as? Boolean),
                )
            } catch (_: JSONException) {
                throw IllegalArgumentException("Invalid URnetwork performance settings")
            }
        }
    }
}

/** Apply only an explicit user choice, before selecting a native provider. Keep PQ and unrelated SDK options. */
internal fun applyUrnetworkDesktopPerformance(
    api: UrnetworkNativeApi,
    device: Long,
    settings: UrnetworkDesktopPerformanceSettings,
) {
    val current = readUrnetworkPerformanceProfile(api, device)
    val expected = buildUrnetworkPerformanceProfile(current, settings)
    api.urnet_device_set_performance_profile(device, expected.toString())
    val actual = readUrnetworkPerformanceProfile(api, device, allowDefault = false)
    check(
        actual.opt("window_type") == expected.opt("window_type") &&
            actual.opt("allow_direct") == expected.opt("allow_direct") &&
            actual.opt("post_quantum_encryption") == expected.opt("post_quantum_encryption")
    ) { "URnetwork SDK did not apply the selected performance profile" }
    if (settings.window != UrnetworkDesktopWindow.AUTO) {
        val wanted = expected.getJSONObject("window_size")
        val applied = actual.optJSONObject("window_size")
        check(
            applied != null &&
                listOf("window_size_min", "window_size_max", "window_size_hard_max").all {
                    applied.optInt(it, -1) == wanted.getInt(it)
                }
        ) { "URnetwork SDK did not apply the selected exit-IP window" }
    }
}

private fun readUrnetworkPerformanceProfile(
    api: UrnetworkNativeApi,
    device: Long,
    allowDefault: Boolean = true,
): JSONObject {
    val profile = UrnetworkNativeLibrary.takeString(api, api.urnet_device_get_performance_profile(device))
    val observed = profile?.takeUnless { it.isBlank() || it == "null" }
    val source = observed ?: if (allowDefault) {
        UrnetworkNativeLibrary.takeString(api, api.urnet_default_performance_profile())
    } else {
        null
    }
    return JSONObject(checkNotNull(source) { "URnetwork SDK performance profile is unavailable" })
}

internal fun buildUrnetworkPerformanceProfile(
    current: JSONObject,
    settings: UrnetworkDesktopPerformanceSettings,
): JSONObject = JSONObject(current.toString()).apply {
    put("window_type", settings.window.name.lowercase(java.util.Locale.ROOT))
    put("allow_direct", settings.allowDirect)
    // A new/unset app profile must retain the pinned SDK's default enabled PQ transport.
    if (opt("post_quantum_encryption") !is Boolean) put("post_quantum_encryption", true)
    if (settings.window != UrnetworkDesktopWindow.AUTO) {
        val size = optJSONObject("window_size") ?: JSONObject()
        size.put("window_size_min", if (settings.fixedIpSize) 1 else 2)
        size.put("window_size_max", if (settings.fixedIpSize) 1 else 6)
        // SDK's max alone is soft. A fixed exit window must not silently grow a second peer.
        size.put("window_size_hard_max", if (settings.fixedIpSize) 1 else 0)
        put("window_size", size)
    }
}
