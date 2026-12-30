package ru.ozero.singboxsubscription

import java.security.MessageDigest
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.UNAVAILABLE_CHAIN_PROTOCOL
import ru.ozero.singboxroom.entity.ProxyProfile

/** Called inside the refresh transaction. Updating the parent in place keeps the ordered FK intact. */
internal suspend fun ProxyProfileDao.replaceSubscriptionProfiles(groupId: Long, incoming: List<ProxyProfile>) {
    val members = getChainMembersForRefresh(groupId)
    if (members.isEmpty()) return replaceForGroup(groupId, incoming)

    val selected = members.associateBy { it.id }
    val checked = incoming.map { profile ->
        val member = selected[profile.id] ?: return@map profile
        if (member.matchesChainStep(profile)) profile else profile.reassign(0L)
    }
    val retained = checked.mapTo(hashSetOf()) { it.id }
    val missing = members.filterNot { it.id in retained }.map { it.unavailableReference() }
    if (missing.isEmpty()) return replaceForGroup(groupId, checked)

    val remaining = missing.associateBy { it.id }.toMutableMap()
    val byIdentity = missing.filter { it.beanBlob.isNotEmpty() }.groupBy { it.beanBlob.toList() }
    val restored = checked.map { profile ->
        if (profile.id in selected) return@map profile
        val identity = profile.chainIdentity() ?: return@map profile
        val match = byIdentity[identity.toList()]?.singleOrNull() ?: return@map profile
        if (remaining.remove(match.id) == null) return@map profile
        profile.reassign(match.id)
    }
    replaceForGroup(groupId, restored + remaining.values)
}

// A regular subscription match can keep an ID across transport changes.
private fun ProxyProfile.matchesChainStep(incoming: ProxyProfile): Boolean {
    val expected = chainIdentity() ?: return false
    return expected.contentEquals(incoming.chainIdentity())
}

private fun ProxyProfile.reassign(newId: Long) =
    copy(id = newId, latencyMs = -1, probeError = null, lastProbeAt = 0)

internal fun ProxyProfile.chainIdentity(): ByteArray? {
    if (protocolType == UNAVAILABLE_CHAIN_PROTOCOL) return beanBlob.takeIf { it.isNotEmpty() }
    return PersistedProfileRecovery.recoverIdentity(beanBlob, protocolType)?.chainIdentity(protocolType)
}

private fun ProxyProfile.unavailableReference(): ProxyProfile {
    if (protocolType == UNAVAILABLE_CHAIN_PROTOCOL) return this
    val bean = PersistedProfileRecovery.recoverIdentity(beanBlob, protocolType)
    return ProxyProfile(
        id = id,
        groupId = groupId,
        name = bean?.safeLabel(name).orEmpty(),
        beanBlob = bean?.chainIdentity(protocolType) ?: byteArrayOf(),
        protocolType = UNAVAILABLE_CHAIN_PROTOCOL,
    )
}

// Keep short display labels only. The step number remains available for links and opaque names.
private val DISPLAY_LABEL = Regex("""[\p{L}\p{So}]{1,16}(?:[ -](?:[\p{L}\p{So}]{1,16}|\d{1,3})){0,4}""")

private fun AbstractBean.safeLabel(label: String): String {
    if (!label.matches(DISPLAY_LABEL) || serverPort !in 1..65535 || serverAddress.isBlank()) return ""
    val fields = PortableProfileJson.encode(this).getJSONObject("values")
    for (key in fields.keys()) {
        val value = fields.get(key).toString().trim()
        if (key != "name" && value.isNotEmpty() && label.contains(value, ignoreCase = true)) return ""
    }
    return label
}

internal fun AbstractBean.chainIdentity(protocolType: Int): ByteArray {
    name = ""
    serverAddress = serverAddress.trim().lowercase()
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(protocolType.toByte())
    return digest.digest(KryoSerializer.serialize(this))
}
