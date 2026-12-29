package ru.ozero.singboxconfig

import ru.ozero.enginescore.WireGuardOutboundConfig

private const val AUTO_SELECT_PROBE_URL = "https://www.gstatic.com/generate_204"

internal fun autoSelectOutbound(count: Int): String {
    val tagList = (0 until count).joinToString(",") { jsonString("proxy-$it") }
    return buildString {
        append("""{"type":"urltest","tag":"proxy","outbounds":[$tagList],""")
        append(""""url":"$AUTO_SELECT_PROBE_URL",""")
        append(""""interval":"3m","tolerance":50,""")
        append(""""interrupt_exist_connections":true,"idle_timeout":"30m"}""")
    }
}

internal fun socksOutbound(
    tag: String,
    host: String,
    port: Int,
    username: String = "",
    password: String = "",
): String = buildString {
    append("""{"type":"socks","tag":${jsonString(tag)},""")
    append(""""server":${jsonString(host)},"server_port":$port""")
    if (username.isNotEmpty()) {
        append(""","username":${jsonString(username)},"password":${jsonString(password)}""")
    }
    append('}')
}

internal fun wireGuardOutbound(wg: WireGuardOutboundConfig, tag: String, detour: String? = null): String =
    buildString {
        append("""{"type":"wireguard","tag":${jsonString(tag)},""")
        append(""""server":${jsonString(wg.serverHost)},"server_port":${wg.serverPort},""")
        val addrs = wg.localAddresses.joinToString(",") { jsonString(it) }
        append(""""local_address":[$addrs],""")
        append(""""private_key":${jsonString(wg.privateKey)},""")
        append(""""peer_public_key":${jsonString(wg.peerPublicKey)},""")
        append(""""mtu":${wg.mtu}""")
        if (wg.keepaliveSeconds > 0) append(""","persistent_keepalive_interval":${wg.keepaliveSeconds}""")
        if (detour != null) append(""","detour":${jsonString(detour)}""")
        append('}')
    }
