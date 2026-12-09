package ru.ozero.desktop.settings

import org.json.JSONException
import org.json.JSONObject

internal fun loadDesktopSubscriptionPresets(): List<DesktopSubscriptionPreset> {
    val json = DesktopSubscriptionPresets::class.java.getResourceAsStream("/singbox/preset_groups.json")
        ?: invalidPresetResource()
    return json.bufferedReader(Charsets.UTF_8).use { reader ->
        val root = try {
            JSONObject(reader.readText())
        } catch (_: JSONException) {
            invalidPresetResource()
        }
        val groups = root.optJSONArray("groups")
            ?: invalidPresetResource()
        buildList {
            for (index in 0 until groups.length()) {
                val group = groups.optJSONObject(index)
                    ?: invalidPresetResource()
                add(
                    DesktopSubscriptionPreset(
                        name = group.optString("name"),
                        url = group.optString("url"),
                    ),
                )
            }
        }
    }
}

private object DesktopSubscriptionPresets

private fun invalidPresetResource(): Nothing =
    throw IllegalStateException("Desktop subscription presets are invalid")
