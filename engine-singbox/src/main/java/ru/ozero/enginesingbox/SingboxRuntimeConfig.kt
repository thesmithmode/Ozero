package ru.ozero.enginesingbox

import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.BeanSupportError
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxconfig.RecoveryFailureCategory
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.protocolLabel

private const val TAG = "SingboxEngine"

internal enum class BuildConfigFailureCategory {
    DESERIALIZATION,
    CANONICALIZATION,
    UNSUPPORTED_PROFILE,
    NO_SUPPORTED_AUTO_PROFILE,
    GENERATION,
    DECODE_FAILED,
    MIGRATION_AMBIGUOUS,
    PROTOCOL_MISMATCH,
    INVALID_REQUIRED_FIELDS,
    CONFIG_GENERATION_FAILED,
    LIBBOX_CONFIG_REJECTED,
}

internal sealed interface BuildConfigResult {
    data class Success(
        val json: String,
        val inputFailures: List<ProfileInputFailure> = emptyList(),
    ) : BuildConfigResult

    data class Failure(
        val category: BuildConfigFailureCategory,
        val reason: BeanSupportError? = null,
        val inputFailures: List<ProfileInputFailure> = emptyList(),
        val exceptionClass: String? = null,
    ) : BuildConfigResult {
        fun stableReason(): String = reason?.let { "profile rejected: $it" } ?: "config failed: $category"
    }
}

private fun RecoveryFailureCategory.toBuildConfigFailureCategory(): BuildConfigFailureCategory = when (this) {
    RecoveryFailureCategory.DECODE_FAILED -> BuildConfigFailureCategory.DECODE_FAILED
    RecoveryFailureCategory.MIGRATION_AMBIGUOUS -> BuildConfigFailureCategory.MIGRATION_AMBIGUOUS
    RecoveryFailureCategory.PROTOCOL_MISMATCH -> BuildConfigFailureCategory.PROTOCOL_MISMATCH
    RecoveryFailureCategory.INVALID_REQUIRED_FIELDS -> BuildConfigFailureCategory.INVALID_REQUIRED_FIELDS
    RecoveryFailureCategory.UNSUPPORTED_PROFILE -> BuildConfigFailureCategory.UNSUPPORTED_PROFILE
    RecoveryFailureCategory.CONFIG_GENERATION_FAILED -> BuildConfigFailureCategory.CONFIG_GENERATION_FAILED
    RecoveryFailureCategory.LIBBOX_CONFIG_REJECTED -> BuildConfigFailureCategory.LIBBOX_CONFIG_REJECTED
}

internal enum class ProfileInputStage {
    MISSING_PROFILE,
    SIZE,
    DESERIALIZATION,
    CANONICALIZATION,
    VALIDATION,
}

internal data class ProfileInputFailure(
    val index: Int,
    val stage: ProfileInputStage,
    val profileId: Long? = null,
    val reason: BeanSupportError? = null,
    val exceptionClass: String? = null,
)

private data class DecodedProfiles(
    val beans: List<AbstractBean>,
    val failures: List<ProfileInputFailure>,
)

internal fun buildPendingConfig(config: EngineConfig.Singbox, probeSocksPort: Int): BuildConfigResult {
    if (config.autoSelectBeanBlobs.isNotEmpty()) return buildAutomaticConfig(config, probeSocksPort)
    val recovery = PersistedProfileRecovery.recover(config.beanBlob, config.protocolType)
    val bean = when (recovery) {
        is RecoveryResult.Success -> recovery.bean
        is RecoveryResult.Failure -> {
            return BuildConfigResult.Failure(
                recovery.category.toBuildConfigFailureCategory(),
                recovery.supportError,
            )
        }
    }
    val wrappers = decodeProfiles(
        config.chainBeanBlobs,
        config.chainProfileIds,
        "chain",
        enforceSizeLimit = false,
        missingProfileIds = config.missingChainProfileIds,
    )
    if (wrappers.failures.isNotEmpty()) {
        return BuildConfigResult.Failure(
            BuildConfigFailureCategory.UNSUPPORTED_PROFILE,
            inputFailures = wrappers.failures,
        )
    }
    val canonicalBean = runCatching { ConfigBuilder.canonicalBean(bean) }
        .getOrElse {
            return BuildConfigResult.Failure(
                BuildConfigFailureCategory.CANONICALIZATION,
                exceptionClass = it.safeExceptionClass(),
            )
        }
    val decision = ConfigBuilder.supportDecisionCanonical(canonicalBean)
    if (decision is BeanSupportDecision.Unsupported) {
        logRejectedProfile(null, canonicalBean.value, decision, "selected")
        return BuildConfigResult.Failure(BuildConfigFailureCategory.UNSUPPORTED_PROFILE, decision.error)
    }
    logCanonicalProfileSummary(config.profileId, canonicalBean.value)
    return runCatching {
        ConfigBuilder.buildSingboxConfigFromCanonical(
            canonicalBean,
            probeSocksPort,
            config.dnsServers,
            config.ipv6Enabled
        )
    }
        .mapCatching {
            if (wrappers.beans.isNotEmpty()) {
                ConfigBuilder.buildProfileChainConfigFromCanonical(
                    canonicalBean,
                    wrappers.beans,
                    probeSocksPort,
                    config.dnsServers,
                    config.ipv6Enabled
                )
            } else {
                it
            }
        }
        .fold(
            onSuccess = { BuildConfigResult.Success(it) },
            onFailure = {
                BuildConfigResult.Failure(
                    BuildConfigFailureCategory.GENERATION,
                    exceptionClass = it.safeExceptionClass(),
                )
            },
        )
}

private fun buildAutomaticConfig(config: EngineConfig.Singbox, probeSocksPort: Int): BuildConfigResult {
    val decoded = decodeProfiles(
        config.autoSelectBeanBlobs,
        config.autoSelectProfileIds,
        "auto-select",
        enforceSizeLimit = true,
    )
    if (decoded.beans.isEmpty()) {
        return BuildConfigResult.Failure(
            BuildConfigFailureCategory.NO_SUPPORTED_AUTO_PROFILE,
            inputFailures = decoded.failures,
        )
    }
    return runCatching {
        ConfigBuilder.buildSingboxAutoConfig(
            decoded.beans.take(MAX_AUTO_SELECT_OUTBOUNDS),
            probeSocksPort,
            config.dnsServers,
            config.ipv6Enabled,
        )
    }
        .fold(
            onSuccess = { BuildConfigResult.Success(it, decoded.failures) },
            onFailure = {
                BuildConfigResult.Failure(
                    BuildConfigFailureCategory.GENERATION,
                    inputFailures = decoded.failures,
                    exceptionClass = it.safeExceptionClass(),
                )
            },
        )
}

internal sealed interface ProxyConfigResult {
    data class Success(val json: String) : ProxyConfigResult
    data class Failure(val reason: String) : ProxyConfigResult
}

internal fun buildProxyRuntimeConfig(
    config: EngineConfig.Singbox,
    port: Int,
    upstream: ConfigBuilder.Upstream?,
): ProxyConfigResult {
    if (upstream != null && config.autoSelectBeanBlobs.isEmpty()) {
        if (config.chainBeanBlobs.isNotEmpty() ||
            config.chainProfileIds.isNotEmpty() ||
            config.missingChainProfileIds.isNotEmpty()
        ) {
            return ProxyConfigResult.Failure("chain unavailable")
        }
    }
    val json = if (config.autoSelectBeanBlobs.isNotEmpty()) {
        val decoded = decodeProfiles(
            config.autoSelectBeanBlobs,
            config.autoSelectProfileIds,
            "chain auto-select",
            enforceSizeLimit = true,
        )
        if (decoded.beans.isEmpty()) return ProxyConfigResult.Failure("chain auto-select rejected")
        runCatching {
            ConfigBuilder.buildAutoChainConfig(
                decoded.beans.take(MAX_AUTO_SELECT_OUTBOUNDS),
                port,
                upstream,
                config.dnsServers,
                config.ipv6Enabled,
            )
        }
            .getOrElse {
                logConfigException("chain auto generation", it)
                return ProxyConfigResult.Failure("chain auto generation failed")
            }
    } else if (config.wireGuardConfig != null) {
        val wgConfig = requireNotNull(config.wireGuardConfig)
        runCatching {
            ConfigBuilder.buildWireGuardChainConfig(
                wgConfig,
                port,
                upstream,
                config.dnsServers,
                config.ipv6Enabled,
            )
        }
            .getOrElse {
                logConfigException("chain wireguard generation", it)
                return ProxyConfigResult.Failure("chain wireguard generation failed")
            }
    } else {
        return buildSelectedProxyConfig(config, port, upstream)
    }
    return ProxyConfigResult.Success(json)
}

private fun buildSelectedProxyConfig(
    config: EngineConfig.Singbox,
    port: Int,
    upstream: ConfigBuilder.Upstream?,
): ProxyConfigResult {
    val recovery = PersistedProfileRecovery.recover(config.beanBlob, config.protocolType)
    val bean = when (recovery) {
        is RecoveryResult.Success -> recovery.bean
        is RecoveryResult.Failure -> {
            return ProxyConfigResult.Failure(
                recovery.supportError?.let { "chain selected profile rejected: $it" }
                    ?: "chain recovery failed: ${recovery.category}",
            )
        }
    }
    val canonicalBean = runCatching { ConfigBuilder.canonicalBean(bean) }
        .getOrElse {
            logConfigException("chain canonicalization", it)
            return ProxyConfigResult.Failure("chain canonicalization failed")
        }
    val decision = ConfigBuilder.supportDecisionCanonical(canonicalBean)
    if (decision is BeanSupportDecision.Unsupported) {
        logRejectedProfile(null, canonicalBean.value, decision, "chain selected")
        return ProxyConfigResult.Failure("chain selected profile rejected: ${decision.error}")
    }
    logCanonicalProfileSummary(config.profileId, canonicalBean.value)
    val wrappers = decodeProfiles(
        config.chainBeanBlobs,
        config.chainProfileIds,
        "chain",
        enforceSizeLimit = false,
        missingProfileIds = config.missingChainProfileIds,
    )
    if (wrappers.failures.isNotEmpty()) return ProxyConfigResult.Failure("chain wrapper rejected")
    val json = runCatching {
        if (wrappers.beans.isNotEmpty()) {
            ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
                canonicalBean,
                wrappers.beans,
                port,
                config.dnsServers,
                config.ipv6Enabled,
            )
        } else {
            ConfigBuilder.buildChainConfigFromCanonical(
                canonicalBean,
                port,
                upstream,
                config.dnsServers,
                config.ipv6Enabled,
            )
        }
    }
        .getOrElse {
            logConfigException("chain generation", it)
            return ProxyConfigResult.Failure("chain generation failed")
        }
    return ProxyConfigResult.Success(json)
}

private fun decodeProfiles(
    blobs: List<ByteArray>,
    profileIds: List<Long>,
    source: String,
    enforceSizeLimit: Boolean,
    missingProfileIds: Set<Long> = emptySet(),
): DecodedProfiles {
    val beans = mutableListOf<AbstractBean>()
    val failures = mutableListOf<ProfileInputFailure>()
    profileIds.forEachIndexed { index, profileId ->
        if (profileId in missingProfileIds && index >= blobs.size) {
            failures += ProfileInputFailure(index, ProfileInputStage.MISSING_PROFILE, profileId)
        }
    }
    blobs.forEachIndexed { index, blob ->
        val profileId = profileIds.getOrNull(index)
        if (profileId in missingProfileIds) {
            failures += ProfileInputFailure(index, ProfileInputStage.MISSING_PROFILE, profileId)
            return@forEachIndexed
        }
        if (enforceSizeLimit && blob.size > MAX_AUTO_SELECT_BLOB_BYTES) {
            failures += ProfileInputFailure(index, ProfileInputStage.SIZE, profileId)
            return@forEachIndexed
        }
        val bean = runCatching { KryoSerializer.deserialize<AbstractBean>(blob) }
            .getOrElse {
                failures += ProfileInputFailure(
                    index,
                    ProfileInputStage.DESERIALIZATION,
                    profileId,
                    exceptionClass = it.safeExceptionClass(),
                )
                return@forEachIndexed
            }
        if (bean is ManualProfileBean) {
            failures += ProfileInputFailure(index, ProfileInputStage.VALIDATION, profileId)
            return@forEachIndexed
        }
        val canonical = runCatching { ConfigBuilder.canonicalBean(bean) }
            .getOrElse {
                failures += ProfileInputFailure(
                    index,
                    ProfileInputStage.CANONICALIZATION,
                    profileId,
                    exceptionClass = it.safeExceptionClass(),
                )
                return@forEachIndexed
            }
        when (val decision = ConfigBuilder.supportDecisionCanonical(canonical)) {
            BeanSupportDecision.Supported -> {
                logCanonicalProfileSummary(profileId, canonical.value)
                beans += canonical.value
            }
            is BeanSupportDecision.Unsupported -> {
                logRejectedProfile(profileId, canonical.value, decision, source)
                failures += ProfileInputFailure(index, ProfileInputStage.VALIDATION, profileId, decision.error)
            }
        }
    }
    failures.forEach {
        PersistentLoggers.warn(
            TAG,
            "singbox input rejected source=$source index=${it.index} " +
                "profileId=${it.profileId ?: "unknown"} stage=${it.stage} " +
                "reason=${it.reason ?: "none"} exceptionClass=${it.exceptionClass ?: "none"}",
        )
    }
    return DecodedProfiles(beans, failures)
}

internal fun List<ProfileInputFailure>.failureCounts(): String =
    groupingBy { failure -> failure.reason?.name ?: failure.stage.name }
        .eachCount()
        .toSortedMap()
        .entries
        .joinToString(",") { (reason, count) -> "$reason:$count" }
        .ifEmpty { "none" }

private fun logRejectedProfile(
    profileId: Long?,
    bean: AbstractBean,
    decision: BeanSupportDecision.Unsupported,
    source: String,
) {
    val standard = bean as? ru.ozero.singboxfmt.StandardV2RayBean
    PersistentLoggers.warn(
        TAG,
        "singbox profile rejected source=$source id=${profileId ?: "unknown"} " +
            "protocol=${bean.protocolLabel()} transport=${standard?.type.orEmpty()} " +
            "security=${standard?.security.orEmpty()} headerType=${standard?.headerType.orEmpty()} " +
            "hasSni=${standard?.sni?.isNotBlank() == true} hasHost=${standard?.host?.isNotBlank() == true} " +
            "reason=${decision.error}",
    )
}

internal fun logConfigException(stage: String, throwable: Throwable) {
    PersistentLoggers.warn(
        TAG,
        "singbox config failure stage=$stage exceptionClass=${throwable.safeExceptionClass()}",
    )
}

private fun logCanonicalProfileSummary(profileId: Long?, bean: AbstractBean) {
    val standard = bean as? StandardV2RayBean ?: return
    val publicKeyLength = standard.realityPublicKey.length
    val shortIdLength = standard.realityShortId.length
    val publicKeyValid = runCatching {
        val padded = standard.realityPublicKey + "=".repeat((4 - publicKeyLength % 4) % 4)
        java.util.Base64.getUrlDecoder().decode(padded).size == 32
    }.getOrDefault(false)
    val shortIdValid = shortIdLength <= 16 &&
        shortIdLength % 2 == 0 &&
        standard.realityShortId.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
    val serverIsIp = standard.serverAddress.trim('[', ']').let { address ->
        ':' in address ||
            address.split('.').let { parts ->
                parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
            }
    }
    val flow = (bean as? VLESSBean)?.flow.orEmpty()
    PersistentLoggers.info(
        TAG,
        "singbox profile summary profileId=${profileId ?: "unknown"} protocol=${bean.protocolLabel()} " +
            "transport=${standard.type} security=${standard.security} flow=$flow serverIsIp=$serverIsIp " +
            "hasSni=${standard.sni.isNotBlank()} hasHost=${standard.host.isNotBlank()} " +
            "publicKeyLength=$publicKeyLength publicKeyValid=$publicKeyValid " +
            "shortIdLength=$shortIdLength shortIdValid=$shortIdValid fingerprint=${standard.realityFingerprint} " +
            "packetEncoding=${standard.packetEncoding} allowInsecure=${standard.allowInsecure}",
    )
}
