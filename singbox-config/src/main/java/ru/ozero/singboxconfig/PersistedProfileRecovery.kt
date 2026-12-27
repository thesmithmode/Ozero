package ru.ozero.singboxconfig

import org.json.JSONObject
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.AnyTlsBean
import ru.ozero.singboxfmt.BeanBlobSchema
import ru.ozero.singboxfmt.DecodedCandidate
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.Hysteria2Bean
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.TuicBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean

enum class PersistedProtocol(val id: Int, val label: String) {
    VLESS(0, "VLESS"),
    VMESS(1, "VMess"),
    TROJAN(2, "Trojan"),
    SHADOWSOCKS(3, "Shadowsocks"),
    HYSTERIA2(4, "Hysteria 2"),
    TUIC(5, "TUIC"),
    ANYTLS(6, "AnyTLS"),
    ENTERPRISE_VPN(7, "IKEv2 / OpenConnect"),
    LOCAL_PROXY(8, "Tor / Psiphon"),
    ;

    fun matches(bean: AbstractBean): Boolean = when (this) {
        VLESS -> bean is VLESSBean
        VMESS -> bean is VMessBean
        TROJAN -> bean is TrojanBean
        SHADOWSOCKS -> bean is ShadowsocksBean
        HYSTERIA2 -> bean is Hysteria2Bean
        TUIC -> bean is TuicBean
        ANYTLS -> bean is AnyTlsBean
        ENTERPRISE_VPN -> bean is EnterpriseVpnBean
        LOCAL_PROXY -> bean is LocalProxyBean
    }

    companion object {
        fun fromId(id: Int): PersistedProtocol? = entries.firstOrNull { it.id == id }
    }
}

enum class RecoveryFailureCategory {
    DECODE_FAILED,
    MIGRATION_AMBIGUOUS,
    PROTOCOL_MISMATCH,
    INVALID_REQUIRED_FIELDS,
    UNSUPPORTED_PROFILE,
    CONFIG_GENERATION_FAILED,
    LIBBOX_CONFIG_REJECTED,
}

object PersistedProfileRecovery {
    fun recover(bytes: ByteArray, expectedProtocolType: Int): RecoveryResult {
        val candidates = KryoSerializer.decodeCandidates(bytes)
        if (candidates.isEmpty()) return failure(RecoveryFailureCategory.DECODE_FAILED)
        val protocol = PersistedProtocol.fromId(expectedProtocolType)
            ?: return failure(RecoveryFailureCategory.PROTOCOL_MISMATCH, candidates)
        return recoverCandidates(candidates, protocol)
    }

    fun recover(bytes: ByteArray, expectedProtocol: PersistedProtocol): RecoveryResult =
        recoverCandidates(KryoSerializer.decodeCandidates(bytes), expectedProtocol)

    fun recoverIdentity(bytes: ByteArray, expectedProtocolType: Int): AbstractBean? {
        return recoverIdentityCandidates(KryoSerializer.decodeCandidates(bytes), expectedProtocolType)
    }

    internal fun recoverIdentityCandidates(
        candidates: List<DecodedCandidate>,
        expectedProtocolType: Int,
    ): AbstractBean? {
        val protocol = PersistedProtocol.fromId(expectedProtocolType) ?: return null
        val canonical = candidates
            .filter { protocol.matches(it.bean) }
            .mapNotNull { candidate ->
                runCatching { ConfigBuilder.canonicalBean(candidate.bean).value }.getOrNull()
            }
        return canonical
            .distinctBy { bean -> KryoSerializer.serialize(bean).toList() }
            .singleOrNull()
    }

    internal fun recoverCandidates(
        candidates: List<DecodedCandidate>,
        expectedProtocolType: Int,
    ): RecoveryResult {
        if (candidates.isEmpty()) return failure(RecoveryFailureCategory.DECODE_FAILED)
        val protocol = PersistedProtocol.fromId(expectedProtocolType)
            ?: return failure(RecoveryFailureCategory.PROTOCOL_MISMATCH, candidates)
        return recoverCandidates(candidates, protocol)
    }

    private fun recoverCandidates(
        candidates: List<DecodedCandidate>,
        expectedProtocol: PersistedProtocol,
    ): RecoveryResult {
        if (candidates.isEmpty()) return failure(RecoveryFailureCategory.DECODE_FAILED)
        val matching = candidates.filter { expectedProtocol.matches(it.bean) }
        if (matching.isEmpty()) return failure(RecoveryFailureCategory.PROTOCOL_MISMATCH, candidates)
        return recoverMatchingCandidates(matching)
    }

    private fun recoverMatchingCandidates(candidates: List<DecodedCandidate>): RecoveryResult {
        val canonical = candidates.mapNotNull { candidate ->
            runCatching { candidate to ConfigBuilder.canonicalBean(candidate.bean) }.getOrNull()
        }
        val decisions = canonical.map { it to ConfigBuilder.supportDecisionCanonical(it.second) }
        val supported = decisions.mapNotNull { (candidate, decision) ->
            candidate.takeIf { decision is BeanSupportDecision.Supported }
        }
        if (supported.isEmpty()) {
            val errors = decisions.mapNotNull { (_, decision) ->
                (decision as? BeanSupportDecision.Unsupported)?.error
            }.distinct()
            return failure(RecoveryFailureCategory.UNSUPPORTED_PROFILE, candidates, errors.singleOrNull())
        }
        val generated = supported.mapNotNull { (candidate, bean) ->
            runCatching {
                val json = when (val value = bean.value) {
                    is EnterpriseVpnBean -> EnterpriseVpnConfig.profile(value)
                    is LocalProxyBean -> value.toJson()
                    else -> ConfigBuilder.buildSingboxConfigFromCanonical(bean)
                }
                JSONObject(json)
                RecoveredCandidate(candidate, bean.value, json)
            }.getOrNull()
        }
        if (generated.isEmpty()) return failure(RecoveryFailureCategory.CONFIG_GENERATION_FAILED, candidates)
        val distinct = generated.distinctBy { "${it.bean::class.java.name}:${it.json}" }
        if (distinct.size > 1) return failure(RecoveryFailureCategory.MIGRATION_AMBIGUOUS, candidates)
        val selected = distinct.single()
        return RecoveryResult.Success(
            bean = selected.bean,
            schema = selected.candidate.schema,
            bytesConsumed = selected.candidate.bytesConsumed,
            blobSize = selected.candidate.blobSize,
            json = selected.json,
        )
    }

    private fun failure(
        category: RecoveryFailureCategory,
        candidates: List<DecodedCandidate> = emptyList(),
        supportError: BeanSupportError? = null,
    ) = RecoveryResult.Failure(category, candidates.map { it.schema }.distinct(), supportError)

    private data class RecoveredCandidate(
        val candidate: DecodedCandidate,
        val bean: AbstractBean,
        val json: String,
    )
}

sealed interface RecoveryResult {
    data class Success(
        val bean: AbstractBean,
        val schema: BeanBlobSchema,
        val bytesConsumed: Int,
        val blobSize: Int,
        val json: String,
    ) : RecoveryResult

    data class Failure(
        val category: RecoveryFailureCategory,
        val detectedSchemas: List<BeanBlobSchema>,
        val supportError: BeanSupportError? = null,
    ) : RecoveryResult
}
