package ru.ozero.desktop.engines.gfvpn

import java.util.Base64
import java.util.UUID
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.enginescore.XhttpSettings
import ru.ozero.singboxfmt.VLESSBean

internal object ImportedXhttpXrayConfig {
    private val fingerprints = setOf(
        "", "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized",
    )

    fun build(bean: VLESSBean, socksPort: Int, credentials: SocksCredentials): String {
        require(socksPort in 1..65535) { "Invalid SOCKS port" }
        return GfVpnRuntimeConfigs.xray(node(bean), socksPort, credentials)
    }

    fun node(bean: VLESSBean): GfVpnNode {
        validateIdentity(bean)
        validateTlsSettings(bean)
        validateOutboundSettings(bean)
        val fingerprint = if (bean.security == "reality") bean.realityFingerprint else bean.utlsFingerprint
        validateReality(bean, fingerprint)
        val settings = XhttpSettings.parse(bean.splithttpMode, bean.splithttpExtra)
        val alpn = if (bean.alpn.isEmpty()) emptyList() else bean.alpn.split(",").map { it.trim() }
        require(alpn.none { it.isEmpty() }) { "Invalid ALPN" }
        return GfVpnNode(
            protocol = GfVpnProtocol.VLESS,
            name = bean.name,
            host = bean.serverAddress,
            port = bean.serverPort,
            secret = bean.uuid,
            flow = bean.flow,
            network = "xhttp",
            security = bean.security,
            sni = bean.sni,
            fingerprint = fingerprint,
            alpn = alpn,
            publicKey = bean.realityPublicKey,
            shortId = bean.realityShortId,
            path = bean.path,
            hostHeader = bean.host,
            xhttpSettings = settings,
        )
    }
    private fun validateIdentity(bean: VLESSBean) {
        require(bean.type in setOf("xhttp", "splithttp")) { "Unsupported transport" }
        require(bean.security in setOf("tls", "reality")) { "Unsupported security" }
        require(bean.encryption in setOf("", "none") && bean.flow.isEmpty()) { "Unsupported VLESS settings" }
        require(bean.serverAddress.isNotBlank() && bean.serverPort in 1..65535) { "Invalid endpoint" }
        val validUuid = runCatching { UUID.fromString(bean.uuid).toString().equals(bean.uuid, ignoreCase = true) }
            .getOrDefault(false)
        require(validUuid) { "Invalid VLESS identity" }
        require(bean.utlsFingerprint in fingerprints) { "Unsupported fingerprint" }
    }

    private fun validateReality(bean: VLESSBean, fingerprint: String) {
        require(fingerprint in fingerprints && (bean.security != "reality" || fingerprint.isNotEmpty())) {
            "Unsupported fingerprint"
        }
        if (bean.security != "reality") return
        require(bean.sni.isNotBlank() && bean.alpn.isEmpty()) { "Unsupported REALITY settings" }
        require(bean.utlsFingerprint.isEmpty() || bean.utlsFingerprint == fingerprint) { "Conflicting fingerprints" }
        val validKey = runCatching { Base64.getUrlDecoder().decode(bean.realityPublicKey).size == 32 }
            .getOrDefault(false)
        require(validKey) { "Invalid REALITY public key" }
        val shortId = bean.realityShortId
        require(
            shortId.length <= 16 &&
                shortId.length % 2 == 0 &&
                shortId.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' },
        ) {
            "Invalid REALITY short ID"
        }
    }

    private fun validateTlsSettings(bean: VLESSBean) {
        require(
            !bean.allowInsecure &&
                bean.certificates.isEmpty() &&
                bean.pinnedPeerCertificateChainSha256.isEmpty() &&
                bean.pinnedPeerCertificatePublicKeySha256.isEmpty() &&
                bean.pinnedPeerCertificateSha256.isEmpty() &&
                !bean.echEnabled &&
                bean.echConfig.isEmpty() &&
                bean.mtlsCertificate.isEmpty() &&
                bean.mtlsCertificatePrivateKey.isEmpty(),
        ) { "Unsupported TLS settings" }
        require(
            !bean.realityDisableX25519Mlkem768 &&
                (bean.security == "reality" || (bean.realityPublicKey.isEmpty() && bean.realityShortId.isEmpty())),
        ) {
            "Unsupported REALITY settings"
        }
    }

    private fun validateOutboundSettings(bean: VLESSBean) {
        require(
            !bean.mux &&
                !bean.singMux &&
                bean.packetEncoding in setOf("", "none") &&
                !bean.wsUseBrowserForwarder &&
                !bean.shUseBrowserForwarder &&
                bean.maxEarlyData == 0 &&
                bean.earlyDataHeaderName.isEmpty(),
        ) { "Unsupported outbound settings" }
    }
}
