package ru.ozero.desktop.settings

import org.json.JSONObject
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy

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

    fun keys(subscriptions: List<DesktopSubscriptionGroup>): Set<String> {
        val urls = groups.map { it.url }
        return subscriptions.mapNotNull { BuiltinSubscriptionPolicy.key(it.url, urls) }.toSet()
    }

    /** Android seeds absent bundled URLs on launch. Never overwrite user-edited sources or cached nodes. */
    fun seedMissing(
        subscriptions: List<DesktopSubscriptionGroup>,
        presets: List<DesktopSingboxPresetGroup> = groups,
        previouslyAddedKeys: Set<String> = emptySet(),
    ): List<DesktopSubscriptionGroup> {
        val available = (DesktopSubscriptionStore.MAX_GROUPS - subscriptions.size).coerceAtLeast(0)
        val additions = missing(subscriptions, presets, previouslyAddedKeys, automatic = true)
            .take(available).mapIndexed { index, preset ->
                DesktopSubscriptionGroup(
                    id = DesktopSubscriptionStore.newGroupId(),
                    name = preset.name,
                    url = preset.url,
                    userOrder = subscriptions.size + index,
                )
            }
        return subscriptions + additions
    }

    /** Presets whose source URL is no longer among the user's subscriptions; user groups stay untouched. */
    fun missing(
        subscriptions: List<DesktopSubscriptionGroup>,
        presets: List<DesktopSingboxPresetGroup> = groups,
    ): List<DesktopSingboxPresetGroup> = missing(subscriptions, presets, emptySet(), automatic = false)

    private fun missing(
        subscriptions: List<DesktopSubscriptionGroup>,
        presets: List<DesktopSingboxPresetGroup>,
        previouslyAddedKeys: Set<String>,
        automatic: Boolean,
    ): List<DesktopSingboxPresetGroup> {
        val urls = BuiltinSubscriptionPolicy.missing(
            presets.map { it.url }, subscriptions.map { it.url }, previouslyAddedKeys, automatic,
        ).toSet()
        return presets.distinctBy { it.url.trim() }.filter { it.url.trim() in urls }
    }
}
