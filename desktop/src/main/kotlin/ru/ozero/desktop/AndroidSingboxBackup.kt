package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_SOCKS_PORT
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.MAX_SINGBOX_CHAIN_PROFILES
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.EnterpriseVpnConfig
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxfmt.VLESSBean

internal class AndroidSingboxBackup private constructor(
    val groups: List<DesktopSubscriptionGroup>,
    val localProfile: SingboxDesktopProfile?,
    val selectedProfile: SingboxDesktopProfile?,
    private val selectionId: String?,
    private val automatic: Boolean,
    private val chain: List<String>,
    private val autoGroup: String?,
    private val pinnedProfile: String?,
    private val excludedCountries: Map<String, Set<String>>,
    private val byeDpiUpstream: Boolean,
    val pausedConnectedOnlyRefresh: Boolean,
    val omittedProfiles: Int,
) {
    fun preferences(base: DesktopUserPreferences): DesktopUserPreferences = base.copy(
        singboxSelectionId = selectionId,
        singboxAutoSelect = automatic,
        singboxAutoGroupId = autoGroup,
        singboxPinnedProfileId = pinnedProfile,
        singboxExcludedCountriesByGroup = excludedCountries,
        desktopProxyChainEnabled = byeDpiUpstream,
        singboxChainProfileIds = chain,
    )

    companion object {
        /** Decode Android's portable scalar values, never serialized classes or raw native commands. */
        fun parse(root: JSONObject): AndroidSingboxBackup {
            val groupsJson = root.getJSONArray("groups")
            require(groupsJson.length() <= DesktopSubscriptionStore.MAX_GROUPS)
            val selected = if (root.has("selected")) profileId(root.get("selected")) else null
            require(selected == null || selected == -1L || selected > 0)
            val pinned = if (root.has("pinnedProfile") && !root.isNull("pinnedProfile")) {
                profileId(root.get("pinnedProfile"))
            } else {
                null
            }
            require(pinned == null || pinned > 0 && pinned == selected)
            val missingPin = missingPin(root, pinned, selected)
            val chainIds = oldChainIds(root.getJSONArray("chain"))
            val protected = (chainIds + listOfNotNull(selected?.takeIf { it > 0 }, pinned)).toSet()
            val restored = restoreGroups(groupsJson, protected)
            val groups = restored.groups
            val idMap = restored.idMap
            val groupIds = restored.groupIds
            val chain = chainIds.map { requireNotNull(idMap[it]) { "Missing Android Sing-box chain member" }.id }
            require(chain.distinct().size == chain.size) { "Duplicate Android Sing-box chain member" }
            val standalone = if (root.has("standalone")) {
                require(selected == null) { "Conflicting Android Sing-box selection" }
                decodeProfile(root.getJSONObject("standalone"))
            } else {
                null
            }
            val picked = selected?.takeIf { it != -1L }?.let {
                requireNotNull(idMap[it]) { "Missing Android Sing-box selected profile" }
            }
            val active = standalone ?: picked?.takeIf { it.importedXhttpJson == null }
                ?.let { SingboxDesktopProfile.parse(it.profileJson) }
            val selectionId = if (selected == -1L) {
                SINGBOX_AUTOMATIC_SELECTION_ID
            } else if (missingPin) {
                SINGBOX_PROFILE_ID_PREFIX + MISSING_ANDROID_PIN
            } else {
                standalone?.desktopSelectionId() ?: picked?.let { SINGBOX_PROFILE_ID_PREFIX + it.id }
            }
            val omitted = groups.sumOf { it.serverCount - it.profiles.size }
            val autoGroup = if (root.has("autoGroup") && !root.isNull("autoGroup")) {
                val sourceGroup = profileId(root.get("autoGroup")).toString()
                requireNotNull(groupIds[sourceGroup]) { "Missing Android Sing-box group" }
            } else {
                null
            }
            val excluded = excludedCountries(root, groupIds)
            val pinnedProfile = if (missingPin) {
                MISSING_ANDROID_PIN
            } else {
                pinned?.let { requireNotNull(idMap[it]) { "Missing Android pinned profile" }.id }
            }
            val byeDpi = if (root.has("byeDpiUpstream")) root.getBoolean("byeDpiUpstream") else false
            return AndroidSingboxBackup(
                groups, standalone, active, selectionId, selected == -1L, chain,
                autoGroup, pinnedProfile, excluded, byeDpi, restored.paused, omitted,
            )
        }

        private fun missingPin(root: JSONObject, pinned: Long?, selected: Long?): Boolean {
            val missing = root.has("missingPinnedProfile")
            if (missing) {
                require(
                    root.get("missingPinnedProfile") == true &&
                        pinned == null &&
                        selected == null &&
                        !root.has("standalone"),
                ) { "Invalid Android Sing-box missing pin" }
            }
            return missing
        }

        private class RestoredGroups(
            val groups: List<DesktopSubscriptionGroup>,
            val idMap: Map<Long, DesktopSubscriptionProfile>,
            val groupIds: Map<String, String>,
            val paused: Boolean,
        )

        private fun restoreGroups(groupsJson: JSONArray, protected: Set<Long>): RestoredGroups {
            val idMap = mutableMapOf<Long, DesktopSubscriptionProfile>()
            val seenIds = mutableSetOf<Long>()
            val groupIds = mutableMapOf<String, String>()
            var paused = false
            val groups = (0 until groupsJson.length()).map { index ->
                val source = groupsJson.getJSONObject(index)
                val group = restoreGroup(source, index, protected, seenIds, idMap)
                if (source.has("id")) {
                    val oldId = profileId(source.get("id"))
                    require(oldId > 0 && groupIds.put(oldId.toString(), group.id) == null)
                }
                if (source.getBoolean("autoUpdate") && group.updateWhenConnectedOnly) {
                    paused = true
                }
                group
            }
            DesktopSubscriptionStore().validateForBackup(groups)
            return RestoredGroups(groups, idMap, groupIds, paused)
        }

        private fun excludedCountries(root: JSONObject, groupIds: Map<String, String>): Map<String, Set<String>> {
            if (!root.has("autoExcludedCountries")) return emptyMap()
            val json = root.getJSONObject("autoExcludedCountries")
            return json.keys().asSequence().associate { oldId ->
                val id = requireNotNull(groupIds[oldId]) { "Missing Android Sing-box group" }
                val values = json.getJSONArray(oldId)
                require(values.length() <= 250)
                val codes = (0 until values.length()).map { values.getString(it) }.toSet()
                require(
                    codes.size == values.length() &&
                        codes.all { ru.ozero.singboxfmt.normalizeSingboxCountry(it) == it },
                )
                id to codes
            }
        }

        private fun restoreGroup(
            source: JSONObject,
            index: Int,
            protected: Set<Long>,
            seenIds: MutableSet<Long>,
            ids: MutableMap<Long, DesktopSubscriptionProfile>,
        ): DesktopSubscriptionGroup {
            val name = source.getString("name")
            val url = source.getString("url")
            val groupId = DesktopSubscriptionStore.newGroupId()
            val profilesJson = source.getJSONArray("profiles")
            require(profilesJson.length() <= DesktopSubscriptionStore.MAX_LOCAL_PROFILES_PER_GROUP)
            val indexed = (0 until profilesJson.length()).map { position ->
                val row = profilesJson.getJSONObject(position)
                val id = profileId(row.get("id"))
                require(id > 0 && seenIds.add(id)) { "Duplicate Android Sing-box profile reference" }
                id to row
            }
            // Reserve distinct desktop identities for the saved selection and chain,
            // even if their Android row IDs refer to aliases near the end of the list.
            val cap = if (url.isEmpty()) {
                DesktopSubscriptionStore.MAX_LOCAL_PROFILES_PER_GROUP
            } else {
                DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP
            }
            val requiredRows = indexed.filter { it.first in protected }.associate { (id, row) ->
                id to restoreRow(id, row, groupId, ids)
            }
            val pendingIds = requiredRows.values.mapTo(mutableSetOf(), DesktopSubscriptionProfile::id)
            require(pendingIds.size <= cap)
            val rows = linkedMapOf<String, DesktopSubscriptionProfile>()
            for ((id, row) in indexed) {
                val required = requiredRows[id]
                if (required == null && rows.size + pendingIds.size >= cap) continue
                val restored = required ?: restoreRow(id, row, groupId, ids)
                rows.putIfAbsent(restored.id, restored)
                pendingIds.remove(restored.id)
            }
            val connectedOnly = url.isNotEmpty() && source.getBoolean("whenConnected")
            return DesktopSubscriptionGroup(
                id = groupId,
                name = name,
                url = url,
                // Do not import Android device's TLS exceptions or turn its VPN-only
                // automatic refresh into an unprotected automatic connection.
                autoUpdate = url.isNotEmpty() && source.getBoolean("autoUpdate") && !connectedOnly,
                updateWhenConnectedOnly = connectedOnly,
                autoUpdateDelayMinutes = source.getInt("delay").coerceIn(
                    DesktopSubscriptionStore.MIN_UPDATE_MINUTES,
                    DesktopSubscriptionStore.MAX_UPDATE_MINUTES,
                ),
                serverCount = indexed.size,
                userOrder = index,
                profiles = rows.values.toList(),
            )
        }

        private fun restoreRow(
            oldId: Long,
            row: JSONObject,
            groupId: String,
            ids: MutableMap<Long, DesktopSubscriptionProfile>,
        ): DesktopSubscriptionProfile {
            val bean = PortableProfileJson.decode(row.getJSONObject("profile"))
            val name = row.getString("name")
            require(name.isNotBlank() && name.length <= DesktopSubscriptionStore.MAX_PROFILE_NAME_LENGTH)
            require(name.none(Char::isISOControl))
            val profile = if (bean is VLESSBean && bean.type in setOf("xhttp", "splithttp")) {
                bean.allowInsecure = false
                DesktopSubscriptionProfile.importedXhttp(groupId, name, bean)
            } else {
                val source = decodeProfile(bean).sourceJson
                DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(groupId, source), name, source)
            }
            return profile.also { ids[oldId] = it }
        }

        private fun oldChainIds(array: JSONArray): List<Long> {
            require(array.length() <= MAX_SINGBOX_CHAIN_PROFILES)
            val chain = (0 until array.length()).map { profileId(array.get(it)) }
            require(chain.all { it > 0 } && chain.distinct().size == chain.size) {
                "Invalid Android Sing-box chain references"
            }
            return chain
        }

        private fun decodeProfile(json: JSONObject): SingboxDesktopProfile =
            decodeProfile(PortableProfileJson.decode(json))

        private fun decodeProfile(bean: AbstractBean): SingboxDesktopProfile {
            when (bean) {
                is LocalProxyBean -> return SingboxDesktopProfile.parse(bean.toJson())
                is EnterpriseVpnBean -> return SingboxDesktopProfile.parse(EnterpriseVpnConfig.profile(bean))
            }
            if (bean is StandardV2RayBean) bean.allowInsecure = false
            val canonical = requireNotNull(ConfigBuilder.supportedCanonicalBean(bean)) {
                "Android profile is not supported by the desktop Sing-box runtime"
            }
            return SingboxDesktopProfile.parse(
                ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
                    selected = canonical,
                    wrappers = emptyList(),
                    socksPort = DESKTOP_SUBSCRIPTION_SOCKS_PORT,
                    ipv6Enabled = false,
                ),
            )
        }

        private fun profileId(value: Any): Long = when (value) {
            is Long -> value
            is Int -> value.toLong()
            else -> throw IllegalArgumentException("Invalid Android Sing-box reference")
        }
    }
}

private const val MISSING_ANDROID_PIN = "missing-android-pin"
