package ru.ozero.singboxconfig

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals

class ConfigBuilderSupportMatrixTest {
    @Test
    fun `support decision rejects unroutable server addresses and accepts port bounds`() {
        val unroutableAddresses = listOf(
            "",
            "localhost",
            " LOCALHOST ",
            "0.0.0.0",
            "::",
            "::0",
            "::1",
            "[::1]",
            "127.0.0.1",
            "127.255.255.255",
        )

        unroutableAddresses.forEach { address ->
            assertEquals(
                BeanSupportDecision.Unsupported(BeanSupportError.INVALID_SERVER),
                ConfigBuilder.supportDecision(bean().apply { serverAddress = address }),
                "Address should be rejected: $address",
            )
        }

        listOf(1, 65_535).forEach { port ->
            assertEquals(
                BeanSupportDecision.Supported,
                ConfigBuilder.supportDecision(bean().apply { serverPort = port }),
                "Port should be accepted: $port",
            )
        }
        listOf(0, 65_536).forEach { port ->
            assertEquals(
                BeanSupportDecision.Unsupported(BeanSupportError.INVALID_PORT),
                ConfigBuilder.supportDecision(bean().apply { serverPort = port }),
                "Port should be rejected: $port",
            )
        }
    }

    @Test
    fun `support decision reports each remaining unsupported V2Ray feature`() {
        val cases = listOf(
            SupportCase("missing uuid", BeanSupportError.MISSING_CREDENTIALS) { uuid = "" },
            SupportCase("unsupported packet encoding", BeanSupportError.UNSUPPORTED_PACKET_ENCODING) {
                packetEncoding = "bad"
            },
            SupportCase("mux", BeanSupportError.UNSUPPORTED_MUX) { mux = true },
            SupportCase("sing mux", BeanSupportError.UNSUPPORTED_MUX) { singMux = true },
            SupportCase("websocket browser forwarder", BeanSupportError.UNSUPPORTED_BROWSER_FORWARDER) {
                wsUseBrowserForwarder = true
            },
            SupportCase("shadowsocks browser forwarder", BeanSupportError.UNSUPPORTED_BROWSER_FORWARDER) {
                shUseBrowserForwarder = true
            },
            SupportCase("gRPC multi mode", BeanSupportError.UNSUPPORTED_GRPC_MULTI_MODE) {
                type = "grpc"
                grpcMultiMode = true
            },
            SupportCase("mTLS certificate", BeanSupportError.UNSUPPORTED_MTLS) { mtlsCertificate = "certificate" },
            SupportCase("mTLS private key", BeanSupportError.UNSUPPORTED_MTLS) {
                mtlsCertificatePrivateKey = "private"
            },
            SupportCase("certificate chain pin", BeanSupportError.UNSUPPORTED_CERTIFICATE_PINNING) {
                pinnedPeerCertificateChainSha256 = "chain-pin"
            },
            SupportCase("certificate public key pin", BeanSupportError.UNSUPPORTED_CERTIFICATE_PINNING) {
                pinnedPeerCertificatePublicKeySha256 = "public-key-pin"
            },
            SupportCase("certificate pin", BeanSupportError.UNSUPPORTED_CERTIFICATE_PINNING) {
                pinnedPeerCertificateSha256 = "certificate-pin"
            },
        )

        cases.forEach { (label, expectedError, configure) ->
            assertEquals(
                BeanSupportDecision.Unsupported(expectedError),
                ConfigBuilder.supportDecision(bean().apply(configure)),
                label,
            )
        }

        val realityCases = listOf(
            SupportCase("missing reality server name", BeanSupportError.MISSING_REALITY_SERVER_NAME) {
                security = "reality"
                serverAddress = "203.0.113.8"
            },
            SupportCase("reality key malformed", BeanSupportError.INVALID_REALITY_PUBLIC_KEY) {
                reality(this).realityPublicKey = "not-base64"
            },
            SupportCase("reality key wrong length", BeanSupportError.INVALID_REALITY_PUBLIC_KEY) {
                reality(this).realityPublicKey = "AQID"
            },
            SupportCase("reality short id odd length", BeanSupportError.INVALID_REALITY_SHORT_ID) {
                reality(this).realityShortId = "abc"
            },
            SupportCase("reality short id non-hex", BeanSupportError.INVALID_REALITY_SHORT_ID) {
                reality(this).realityShortId = "xy"
            },
            SupportCase("reality short id too long", BeanSupportError.INVALID_REALITY_SHORT_ID) {
                reality(this).realityShortId = "0123456789abcdef0"
            },
            SupportCase("unsupported reality option", BeanSupportError.UNSUPPORTED_REALITY_OPTIONS) {
                reality(this).realityDisableX25519Mlkem768 = true
            },
        )

        realityCases.forEach { (label, expectedError, configure) ->
            assertEquals(
                BeanSupportDecision.Unsupported(expectedError),
                ConfigBuilder.supportDecision(bean().apply(configure)),
                label,
            )
        }
    }

    private fun bean(): VLESSBean = VLESSBean().apply {
        serverAddress = "proxy.example.com"
        serverPort = 443
        uuid = "12345678-1234-1234-1234-123456789abc"
        type = "tcp"
        security = "none"
    }

    private fun reality(bean: VLESSBean): VLESSBean = bean.apply {
        security = "reality"
        serverAddress = "proxy.example.com"
        sni = "front.example.com"
        realityPublicKey = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"
        realityShortId = "ab12"
    }

    private data class SupportCase(
        val label: String,
        val expectedError: BeanSupportError,
        val configure: VLESSBean.() -> Unit,
    )
}
