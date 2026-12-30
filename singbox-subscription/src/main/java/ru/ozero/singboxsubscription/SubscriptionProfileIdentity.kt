package ru.ozero.singboxsubscription

import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxroom.entity.ProxyProfile

internal fun ProxyProfile.stableBaseIdentityKey(): String =
    recoveredIdentityBean()?.stableBaseIdentityKey(groupId, protocolType)
        ?: listOf(groupId, protocolType, beanBlob.contentHashCode()).joinToString("|")

internal fun AbstractBean.stableBaseIdentityKey(groupId: Long, protocolType: Int): String =
    listOf(groupId, protocolType, "$serverAddress|$serverPort|${stableCredentialKey()}").joinToString("|")

private fun ProxyProfile.stableFullIdentityKey(): String =
    listOf(
        stableBaseIdentityKey(),
        recoveredIdentityBean()
            ?.stableRuntimeKey()
            ?: "",
    ).joinToString("|")

internal fun ProxyProfile.confirmationConfig(): String =
    ConfigBuilder.buildSingboxConfig(requireNotNull(recoveredIdentityBean()))

internal fun ProxyProfile.confirmationConfigOrNull(): String? =
    runCatching { confirmationConfig() }.getOrNull()

private fun AbstractBean.stableCredentialKey(): String = when (this) {
    is VLESSBean -> "uuid=${uuid.trim()}"
    is VMessBean -> "uuid=${uuid.trim()}"
    is TrojanBean -> "password=${password.trim()}"
    is ShadowsocksBean -> "method=${method.trim()}|password=${password.trim()}"
    is ru.ozero.singboxfmt.TuicBean -> "uuid=$uuid|password=$password"
    is ru.ozero.singboxfmt.ModernTlsBean -> "password=$password"
    is StandardV2RayBean -> "uuid=${uuid.trim()}"
    else -> "blob=${listOf(serverAddress.trim(), serverPort, name.trim()).hashCode()}"
}

private fun ProxyProfile.recoveredIdentityBean(): AbstractBean? =
    PersistedProfileRecovery.recoverIdentity(beanBlob, protocolType)

private fun AbstractBean.stableRuntimeKey(): String = when (this) {
    is ru.ozero.singboxfmt.ModernTlsBean -> ru.ozero.singboxfmt.PortableProfileJson.encode(this)
        .getJSONObject("values").apply {
            remove("name")
            remove("serverAddress")
            remove("serverPort")
            remove("password")
            remove("uuid")
        }.toString()
    is VLESSBean -> listOf(
        standardV2RayRuntimeKey(),
        "flow=${flow.trim()}",
    ).joinToString("|")
    is VMessBean -> listOf(
        standardV2RayRuntimeKey(),
        "alterId=$alterId",
        "encryption=${encryption.trim()}",
    ).joinToString("|")
    is StandardV2RayBean -> standardV2RayRuntimeKey()
    is ShadowsocksBean -> listOf(
        "plugin=${plugin.trim()}",
        "pluginOpts=${pluginOpts.trim()}",
    ).joinToString("|")
    else -> ""
}

internal fun stableIdentityKeysForTest(bean: AbstractBean, groupId: Long = 1L): Pair<String, String> {
    val profile = ProxyProfile(
        groupId = groupId,
        name = bean.name,
        beanBlob = KryoSerializer.serialize(bean),
        protocolType = RawUpdater.protocolTypeOf(bean),
    )
    return profile.stableBaseIdentityKey() to profile.stableFullIdentityKey()
}

internal fun stableBeanKeysForTest(bean: AbstractBean): Pair<String, String> =
    bean.stableCredentialKey() to bean.stableRuntimeKey()

internal fun corruptedStableIdentityKeysForTest(blob: ByteArray, groupId: Long = 1L): Pair<String, String> {
    val profile = ProxyProfile(
        groupId = groupId,
        name = "corrupted",
        beanBlob = blob,
        protocolType = RawUpdater.PROTOCOL_VLESS,
    )
    return profile.stableBaseIdentityKey() to profile.stableFullIdentityKey()
}

private fun StandardV2RayBean.standardV2RayRuntimeKey(): String {
    val fields = listOf(
        "type=${type.trim()}",
        "security=${security.trim()}",
        "sni=${sni.trim()}",
        "host=${host.trim()}",
        "path=${path.trim()}",
        "grpcServiceName=${grpcServiceName.trim()}",
        "maxEarlyData=$maxEarlyData",
        "earlyDataHeaderName=${earlyDataHeaderName.trim()}",
        "splithttpMode=${splithttpMode.trim()}",
        "headerType=${headerType.trim()}",
        "mKcpSeed=${mKcpSeed.trim()}",
        "quicSecurity=${quicSecurity.trim()}",
        "quicKey=${quicKey.trim()}",
        "alpn=${alpn.trim()}",
        "allowInsecure=$allowInsecure",
        "utlsFingerprint=${utlsFingerprint.trim()}",
        "realityPublicKey=${realityPublicKey.trim()}",
        "realityShortId=${realityShortId.trim()}",
    )
    return if (type.trim().lowercase() in setOf("xhttp", "splithttp")) {
        (fields + "splithttpExtra=$splithttpExtra").joinToString("") { "${it.length}:$it" }
    } else {
        fields.joinToString("|")
    }
}
