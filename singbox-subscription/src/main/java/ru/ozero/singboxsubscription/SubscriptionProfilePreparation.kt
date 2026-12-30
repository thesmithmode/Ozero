package ru.ozero.singboxsubscription

import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.capSubscriptionCandidates
import ru.ozero.singboxfmt.collectSubscriptionCandidates
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.UNAVAILABLE_CHAIN_PROTOCOL
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxsubscription.parser.Base64BundleParser
import ru.ozero.singboxsubscription.parser.RawShareLinksParser

internal const val MAX_PROFILES_PER_GROUP = 2_000

internal class SubscriptionProfilePreparation(
    private val profileDao: ProxyProfileDao,
    private val onRejectedModern: (Int) -> Unit,
) {

    fun parseProfiles(groupId: Long, body: String, referenced: List<ProxyProfile>): List<ProxyProfile> {
        var rejectedModern = 0
        val parsedBeans = Base64BundleParser.parse(body) { rejectedModern++ }
            .ifEmpty { RawShareLinksParser.parseSubscription(body) { rejectedModern++ } }
        if (rejectedModern > 0) {
            onRejectedModern(rejectedModern)
        }
        if (parsedBeans.isEmpty()) throw SubscriptionNoProfilesException()
        val cachedKeys = referencedKeys(groupId, parsedBeans, referenced)
        logSupportDiagnostics(groupId, parsedBeans.take(MAX_PROFILES_PER_GROUP))
        var index = 0
        val profiles = collectSubscriptionCandidates(parsedBeans, MAX_PROFILES_PER_GROUP, cachedKeys) { bean ->
            if (ConfigBuilder.supportDecision(bean) !is BeanSupportDecision.Supported) {
                return@collectSubscriptionCandidates null
            }
            val idx = index++
            val profile = ProxyProfile(
                groupId = groupId,
                name = bean.name.ifBlank { "Server ${idx + 1}" },
                beanBlob = KryoSerializer.serialize(bean),
                protocolType = RawUpdater.protocolTypeOf(bean),
                userOrder = idx,
            )
            ConfigBuilder.buildSingboxConfig(bean) to profile
        }.candidates
        if (profiles.isEmpty()) throw SubscriptionNoProfilesException()
        if (profiles.size <= MAX_PROFILES_PER_GROUP) return profiles
        val keys = profiles.associateWith { it.confirmationConfig() }
        return capSubscriptionCandidates(profiles, MAX_PROFILES_PER_GROUP, cachedKeys) { keys.getValue(it) }
    }

    private fun referencedKeys(
        groupId: Long,
        beans: List<AbstractBean>,
        referenced: List<ProxyProfile>,
    ): Set<String> {
        val exact = referenced.mapNotNull { it.confirmationConfigOrNull() }.toMutableSet()
        val bases = referenced.filter { it.protocolType != UNAVAILABLE_CHAIN_PROTOCOL }
            .groupingBy { it.stableBaseIdentityKey() }.eachCount().filterValues { it == 1 }.keys
        val missing = referenced.filter { it.protocolType == UNAVAILABLE_CHAIN_PROTOCOL }
            .mapNotNull { it.chainIdentity()?.toList() }.toSet()
        if (bases.isEmpty() && missing.isEmpty()) return exact
        val found = mutableMapOf<String, String?>()
        for (bean in beans) {
            val canonical = ConfigBuilder.supportedCanonicalBean(bean)?.value ?: continue
            val protocol = RawUpdater.protocolTypeOf(canonical)
            val base = canonical.stableBaseIdentityKey(groupId, protocol)
            val matches = mutableListOf<String>()
            if (base in bases) matches.add(base)
            if (missing.isNotEmpty()) {
                val identity = canonical.chainIdentity(protocol).toList()
                if (identity in missing) matches.add("chain:$identity")
            }
            if (matches.isEmpty()) continue
            val config = ConfigBuilder.buildSingboxConfig(bean)
            for (key in matches) {
                if (key !in found) {
                    found[key] = config
                } else if (found[key] != config) {
                    found[key] = null
                }
            }
        }
        exact.addAll(found.values.filterNotNull())
        return exact
    }

    suspend fun retainStableIds(
        groupId: Long,
        profiles: List<ProxyProfile>,
        referenced: List<ProxyProfile>,
    ): List<ProxyProfile> {
        val existingProfiles = (profileDao.getAutoCandidatesByGroupId(groupId, MAX_PROFILES_PER_GROUP) + referenced)
            .distinctBy { it.id }
        val incomingBaseKeyCounts = profiles
            .groupingBy { it.stableBaseIdentityKey() }
            .eachCount()
        val existingByBaseIdentity = existingProfiles
            .groupBy { it.stableBaseIdentityKey() }
            .mapValues { (_, matches) -> matches.toMutableList() }
        val existingByFullIdentity = existingProfiles
            .groupBy { it.confirmationConfigOrNull() }
            .mapValues { (_, matches) -> matches.toMutableList() }
        return profiles.map { profile ->
            val baseKey = profile.stableBaseIdentityKey()
            val useFullKey = (incomingBaseKeyCounts[baseKey] ?: 0) > 1 ||
                ((existingByBaseIdentity[baseKey]?.size ?: 0) > 1)
            val matched = if (useFullKey) {
                existingByFullIdentity[profile.confirmationConfig()]?.removeFirstOrNull()
            } else {
                existingByBaseIdentity[baseKey]?.removeFirstOrNull()
            }
            if (matched != null) {
                profile.copy(
                    id = matched.id,
                    latencyMs = matched.latencyMs,
                    probeError = matched.probeError,
                    lastProbeAt = matched.lastProbeAt,
                )
            } else {
                profile
            }
        }
    }
}
