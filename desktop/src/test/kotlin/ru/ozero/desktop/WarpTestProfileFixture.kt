package ru.ozero.desktop

import java.util.Base64

internal fun warpTestProfileConfig(endpoint: String): String {
    val key = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
    return """
        [Interface]
        PrivateKey = $key
        Address = 10.64.0.2/32
        DNS = 1.1.1.1
        MTU = 1280
        Jc = 5
        Jmin = 100
        Jmax = 200

        [Peer]
        PublicKey = $key
        AllowedIPs = 0.0.0.0/0
        Endpoint = $endpoint
        PersistentKeepalive = 25
    """.trimIndent()
}
