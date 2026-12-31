package ru.ozero.desktop.settings

import org.json.JSONObject
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity

/** Android app/src/main/assets/singbox/preset_groups.json, bundled into the desktop build unchanged. */
internal data class DesktopSingboxPresetGroup(
    val name: String, val url: String, val provider: String = "", val id: String = "",
    val previousUrls: List<String> = emptyList(),
)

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
            DesktopSingboxPresetGroup(
                name = group.getString("name"), url = group.getString("url"),
                provider = group.optString("provider"), id = group.optString("id"),
                previousUrls = if (group.has("previousUrls")) {
                    group.getJSONArray("previousUrls").let { urls ->
                        (0 until urls.length()).map { urls.getString(it) }
                    }
                } else {
                    emptyList()
                },
            )
        }.distinctBy(DesktopSingboxPresetGroup::url)
    }

    fun keys(subscriptions: List<DesktopSubscriptionGroup>): Set<String> {
        val urls = groups.map { it.url }
        val identities = identities(groups)
        return subscriptions.mapNotNull {
            BuiltinSubscriptionIdentity.find(it.url, identities)?.key ?: BuiltinSubscriptionPolicy.key(it.url, urls)
        }.toSet()
    }

    fun migrateKeys(keys: Set<String>): Set<String> = BuiltinSubscriptionIdentity.migrate(keys, identities(groups))

    fun presetKey(preset: DesktopSingboxPresetGroup): String? = identities(listOf(preset)).singleOrNull()?.key

    /** Android seeds absent bundled URLs on launch. Never overwrite user-edited sources or cached nodes. */
    fun seedMissing(
        subscriptions: List<DesktopSubscriptionGroup>,
        presets: List<DesktopSingboxPresetGroup> = groups,
        previouslyAddedKeys: Set<String> = emptySet(),
        initialize: (DesktopSingboxPresetGroup, DesktopSubscriptionGroup) -> DesktopSubscriptionGroup = { _, group ->
            group
        },
    ): List<DesktopSubscriptionGroup> {
        val migrated = migrateGroups(subscriptions, presets)
        val available = (DesktopSubscriptionStore.MAX_GROUPS - migrated.size).coerceAtLeast(0)
        val additions = missing(migrated, presets, previouslyAddedKeys, automatic = true)
            .take(available).mapIndexed { index, preset ->
                val group = DesktopSubscriptionGroup(
                    id = DesktopSubscriptionStore.newGroupId(),
                    name = preset.name,
                    url = preset.url,
                    userOrder = subscriptions.size + index,
                    builtinPresetKey = presetKey(preset),
                )
                initialize(preset, group)
            }
        val existing = migrated.map { group ->
            val key = group.builtinPresetKey ?: return@map group
            if (group.hasCachedServers() || group.lastUpdated != 0L || group.expiryDate != 0L) return@map group
            val preset = presets.singleOrNull { it.url == group.url && presetKey(it) == key }
            if (preset == null) group else initialize(preset, group)
        }
        return existing + additions
    }

    private fun DesktopSubscriptionGroup.hasCachedServers(): Boolean =
        profiles.isNotEmpty() || unavailableChainNames.isNotEmpty() || serverCount != 0

    private fun migrateGroups(
        subscriptions: List<DesktopSubscriptionGroup>,
        presets: List<DesktopSingboxPresetGroup>,
    ): List<DesktopSubscriptionGroup> {
        val identities = identities(presets)
        return subscriptions.map { group ->
            val preset = identities.singleOrNull { it.key == group.builtinPresetKey }
            if (preset == null || preset.previousUrls.none { it.trim() == group.url.trim() }) {
                group
            } else if (subscriptions.count { it.builtinPresetKey == preset.key } != 1) {
                group
            } else if (
                subscriptions.any { other ->
                    val matchingUrl = other.url.trim() == preset.url.trim() ||
                        preset.previousUrls.any { it.trim() == other.url.trim() }
                    other !== group && matchingUrl
                }
            ) {
                group
            } else {
                group.copy(url = preset.url)
            }
        }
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
        val identities = identities(presets)
        val migratedKeys = BuiltinSubscriptionIdentity.migrate(previouslyAddedKeys, identities)
        val urls = BuiltinSubscriptionPolicy.missing(
            presets.map { it.url }, subscriptions.map { it.url }, previouslyAddedKeys, automatic,
        ).toSet()
        val occupiedUrls = subscriptions.mapTo(mutableSetOf()) { it.url.trim() }
        val occupiedKeys = subscriptions.mapNotNullTo(mutableSetOf()) { it.builtinPresetKey }
        return presets.distinctBy { it.url.trim() }.filter {
            it.url.trim() in urls &&
                it.previousUrls.none { old -> old.trim() in occupiedUrls } &&
                BuiltinSubscriptionIdentity.find(it.url, identities)?.key !in occupiedKeys &&
                (!automatic || BuiltinSubscriptionIdentity.find(it.url, identities)?.key !in migratedKeys)
        }
    }

    private fun identities(presets: List<DesktopSingboxPresetGroup>) = presets
        .filter { it.provider.isNotEmpty() && it.id.isNotEmpty() }
        .map { BuiltinSubscriptionIdentity.Preset(it.provider, it.id, it.url, it.previousUrls) }
}
