package ru.ozero.desktop.settings

import org.json.JSONObject

/** Android app/src/main/assets/singbox/preset_groups.json, bundled into the desktop build unchanged. */
internal data class DesktopSingboxPresetGroup(val name: String, val url: String)

internal object DesktopSingboxPresets {
    private const val RESOURCE = "ozero-android-assets/singbox/preset_groups.json"

    val groups: List<DesktopSingboxPresetGroup> by lazy {
        val text = requireNotNull(DesktopSingboxPresets::class.java.classLoader.getResourceAsStream(RESOURCE)) {
            "Bundled sing-box preset subscriptions are missing"
        }.use { it.readBytes().decodeToString() }
        parse(text)
    }

    fun parse(json: String): List<DesktopSingboxPresetGroup> {
        val array = JSONObject(json).getJSONArray("groups")
        return (0 until array.length()).map { index ->
            val group = array.getJSONObject(index)
            DesktopSingboxPresetGroup(name = group.getString("name"), url = group.getString("url"))
        }.distinctBy(DesktopSingboxPresetGroup::url)
    }

    /** Presets whose source URL is no longer among the user's subscriptions; user groups stay untouched. */
    fun missing(
        subscriptions: List<DesktopSubscriptionGroup>,
        presets: List<DesktopSingboxPresetGroup> = groups,
    ): List<DesktopSingboxPresetGroup> {
        val urls = subscriptions.mapTo(mutableSetOf()) { it.url.trim() }
        return presets.filterNot { it.url in urls }
    }
}
