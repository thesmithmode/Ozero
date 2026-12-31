package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.ERROR_CODES
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.HEX_256
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.ID
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MAX_GROUPS
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MAX_LOCAL_PROFILES_PER_GROUP
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MAX_NAME_LENGTH
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MAX_PROFILE_BYTES
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MAX_PROFILE_NAME_LENGTH
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MAX_PROFILES_PER_GROUP
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MAX_UPDATE_MINUTES
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MAX_URL_LENGTH
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.MIN_UPDATE_MINUTES
import ru.ozero.desktop.settings.DesktopSubscriptionStore.Companion.profileId

internal fun DesktopSubscriptionProfile.parseSingboxOrValidateXhttp(): SingboxDesktopProfile? {
    if (importedXhttpJson == null) return SingboxDesktopProfile.parse(profileJson)
    require(profileJson.isEmpty() && importedXhttpBean() != null)
    return null
}

internal fun validateGroups(groups: List<DesktopSubscriptionGroup>) {
    require(groups.size <= MAX_GROUPS) { "Too many desktop subscriptions" }
    groups.forEach(::validateGroup)
    require(groups.map(DesktopSubscriptionGroup::id).distinct().size == groups.size) {
        "Subscription IDs must be unique"
    }
    require(groups.map(DesktopSubscriptionGroup::userOrder).sorted() == groups.indices.toList()) {
        "Subscription order must be contiguous"
    }
}

private fun validateGroup(group: DesktopSubscriptionGroup) {
    require(ID.matches(group.id)) { "Subscription ID is invalid" }
    require(group.name.isNotBlank() && group.name.length <= MAX_NAME_LENGTH) { "Subscription name is invalid" }
    require(group.local || group.url.length <= MAX_URL_LENGTH && isSupportedSubscriptionUrl(group.url)) {
        "Subscription URL must be a valid HTTP or HTTPS URL"
    }
    require(!group.local || !group.autoUpdate && !group.allowInsecureTls) { "Local catalogue cannot refresh" }
    require(group.autoUpdateDelayMinutes in MIN_UPDATE_MINUTES..MAX_UPDATE_MINUTES) {
        "Subscription update interval is invalid"
    }
    require(group.lastUpdated >= 0 && group.lastAttemptAt >= 0 && group.userOrder >= 0) {
        "Subscription timestamps or order are invalid"
    }
    require(group.lastRefreshErrorCode == null || group.lastRefreshErrorCode in ERROR_CODES) {
        "Subscription refresh error code is invalid"
    }
    val validTraffic = group.serverCount >= 0 && group.bytesUsed >= 0
    require(validTraffic && group.bytesRemaining >= 0 && group.expiryDate >= 0) {
        "Subscription metadata is invalid"
    }
    val profileLimit = if (group.local) MAX_LOCAL_PROFILES_PER_GROUP else MAX_PROFILES_PER_GROUP
    require(group.profiles.size <= profileLimit) { "Too many profiles in subscription" }
    require(group.unavailableChainNames.size <= MAX_SINGBOX_CHAIN_PROFILES)
    group.unavailableChainNames.forEach { (id, name) ->
        require(HEX_256.matches(id) && name.isNotBlank() && name.length <= MAX_PROFILE_NAME_LENGTH)
    }
    require(group.profiles.map(DesktopSubscriptionProfile::id).distinct().size == group.profiles.size) {
        "Subscription profile IDs must be unique"
    }
    group.profiles.forEach { profile -> validateProfile(group, profile) }
}

private fun validateProfile(group: DesktopSubscriptionGroup, profile: DesktopSubscriptionProfile) {
    require(HEX_256.matches(profile.id)) { "Subscription profile ID is invalid" }
    val xhttp = profile.importedXhttpJson
    val content = xhttp ?: profile.profileJson
    val expectedId = if (xhttp == null) {
        profileId(group.id, content)
    } else {
        DesktopSubscriptionStore.xhttpProfileId(group.id, content)
    }
    val occurrence = profile.localOccurrence
    val validId = if (occurrence == null) {
        profile.id == expectedId
    } else {
        group.local &&
            occurrence in 1 until MAX_LOCAL_PROFILES_PER_GROUP &&
            profile.id == DesktopSubscriptionStore.localDuplicateProfileId(expectedId, occurrence)
    }
    require(validId) {
        "Subscription profile ID does not match its data"
    }
    require(profile.name.isNotBlank() && profile.name.length <= MAX_PROFILE_NAME_LENGTH) {
        "Subscription profile name is invalid"
    }
    require(content.toByteArray(Charsets.UTF_8).size <= MAX_PROFILE_BYTES) {
        "Subscription profile exceeds the size limit"
    }
    val parsed = profile.parseSingboxOrValidateXhttp()
    require(parsed == null || group.local || !parsed.manualOnly) {
        "Remote subscriptions cannot contain manual profiles"
    }
}
