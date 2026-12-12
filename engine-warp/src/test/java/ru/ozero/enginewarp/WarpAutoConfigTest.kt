package ru.ozero.enginewarp

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.URI
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal class WarpAutoConfigTest : WarpMirrorFixture() {
    @Test
    fun `register parses raw WireGuard conf body to WarpConfig`() = runTest {
        val http = FakeHttpClient(Result.success(sampleConf))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isSuccess, "expected success, got ${result.exceptionOrNull()?.message}")
        val cfg = result.getOrThrow().config
        assertEquals("AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=", cfg.privateKey)
        assertEquals(
            "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=",
            cfg.peerPublicKey,
        )
        assertEquals("engage.cloudflareclient.com:4500", cfg.peerEndpoint)
        assertTrue(cfg.interfaceAddressV4.startsWith("172.16.0.2"))
        assertTrue(cfg.interfaceAddressV6.startsWith("2606:4700:110"))
        assertEquals(1280, cfg.mtu)
        assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111"), cfg.dnsServers)
        assertEquals(25, cfg.keepaliveSeconds)
        assertEquals("", cfg.accountLicense, "proxy mirrors не возвращают Cloudflare license")
        assertEquals("", cfg.publicKey, "proxy mirrors не возвращают public key (priv достаточен)")
    }

    @Test
    fun `register accepts JSON wrapper success_data with conf string`() = runTest {
        val wrapped = """{"success":true,"data":${escape(sampleConf)}}"""
        val http = FakeHttpClient(Result.success(wrapped))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isSuccess, "JSON-wrapped success ответ должен парситься")
    }

    @Test
    fun `register accepts JSON wrapper configs map first value`() = runTest {
        val wrapped = """{"configs":{"Текущая страна":${escape(sampleConf)}}}"""
        val http = FakeHttpClient(Result.success(wrapped))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isSuccess, "Map<country, conf> JSON ответ должен парситься")
    }

    @Test
    fun `register treats success_false as mirror failure (proxy перегружен)`() = runTest {
        val overloaded =
            """{"success":false,"message":"Слишком много желающих — попробуй через 10 секунд"}"""
        val http = FakeHttpClient(Result.success(overloaded))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure, "success=false из mirror — это failure, не успех")
    }

    @Test
    fun `register sends fixed JSON body without client public key`() = runTest {
        val http = FakeHttpClient(Result.success(sampleConf))
        val auto = singleMirrorConfig(http)

        auto.register()

        val call = assertNotNull(http.lastCall)
        assertTrue(call.body.contains("\"selectedServices\":[]"))
        assertTrue(call.body.contains("\"siteMode\":\"all\""))
        assertTrue(call.body.contains("\"deviceType\":\"computer\""))
        assertTrue(call.body.contains("\"endpoint\":\"162.159.195.1:500\""))
        assertTrue(
            !call.body.contains("\"key\""),
            "Proxy-зеркала генерируют ключ серверной стороной — клиент не отправляет",
        )
    }

    @Test
    fun `register hits one of provided mirrors`() = runTest {
        val http = FakeHttpClient(Result.success(sampleConf))
        val auto = ProxyWarpAutoConfig(
            httpClient = http,
            mirrors = listOf("https://only-mirror.example/api/warp"),
            concurrency = 1,
            shuffler = { it },
            base64Decoder = { Base64.getDecoder().decode(it) },
        )

        auto.register()

        assertEquals("https://only-mirror.example/api/warp", http.lastCall?.url)
    }

    @Test
    fun `register network failure returns Result_failure`() = runTest {
        val http = FakeHttpClient(Result.failure(IOException("boom")))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure)
    }

    @Test
    fun `register garbage body without Interface section fails`() = runTest {
        val http = FakeHttpClient(Result.success("Payment required\nDEPLOYMENT_DISABLED"))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message?.contains("Interface", ignoreCase = true) == true,
        )
    }

    @Test
    fun `register conf без PrivateKey возвращает failure`() = runTest {
        val malformed = """
            [Interface]
            Address = 1.2.3.4
            [Peer]
            PublicKey = abc
            Endpoint = h:1
        """.trimIndent()
        val http = FakeHttpClient(Result.success(malformed))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("PrivateKey") == true)
    }

    @Test
    fun `register conf без Peer endpoint возвращает failure`() = runTest {
        val malformed = """
            [Interface]
            PrivateKey = priv
            Address = 1.2.3.4
            [Peer]
            PublicKey = pub
        """.trimIndent()
        val http = FakeHttpClient(Result.success(malformed))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("Endpoint") == true)
    }

    @Test
    fun `register пустой список зеркал возвращает failure`() = runTest {
        val http = FakeHttpClient(Result.success(sampleConf))
        val auto = ProxyWarpAutoConfig(
            httpClient = http,
            mirrors = emptyList(),
            concurrency = 1,
        )

        val result = auto.register()

        assertTrue(result.isFailure)
    }

    @Test
    fun `register пробует все зеркала когда первые fail`() = runTest {
        val responses = ArrayDeque(
            listOf(
                Result.failure<String>(IOException("503")),
                Result.failure<String>(IOException("read timeout")),
                Result.success(sampleConf),
            ),
        )
        val http = QueueHttpClient(responses)
        val auto = ProxyWarpAutoConfig(
            httpClient = http,
            mirrors = listOf("https://m1/api", "https://m2/api", "https://m3/api"),
            concurrency = 1,
            shuffler = { it },
        )

        val result = auto.register()

        assertTrue(result.isSuccess, "Должен fallthrough на третье зеркало после 2 fail")
        assertEquals(3, http.callCount)
    }

    @Test
    fun `parses configBase64 response from real mirror format`() = runTest {
        val b64 = Base64.getEncoder().encodeToString(sampleConf.toByteArray())
        val body = """{"success":true,"content":{"configBase64":"$b64","qrCodeBase64":"abc"}}"""
        val http = FakeHttpClient(Result.success(body))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isSuccess, "configBase64 ответ обязан декодироваться")
        val cfg = result.getOrThrow().config
        assertEquals("AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=", cfg.privateKey)
        assertEquals("bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=", cfg.peerPublicKey)
        assertEquals("engage.cloudflareclient.com:4500", cfg.peerEndpoint)
    }
}

internal class WarpMirrorProfileParsingTest : WarpMirrorFixture() {
    @Test
    fun `register парсит AWG параметры когда присутствуют в conf`() = runTest {
        val awgConf = """
            [Interface]
            PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
            Address = 172.16.0.2, 2606:4700:110:8af5:7421:75f0:3c0f:f366
            DNS = 1.1.1.1, 2606:4700:4700::1111
            MTU = 1280
            Jc = 7
            Jmin = 50
            Jmax = 150
            S1 = 10
            S2 = 20
            H1 = 100
            H2 = 200
            H3 = 300
            H4 = 400

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = engage.cloudflareclient.com:4500
            PersistentKeepalive = 25
        """.trimIndent()
        val http = FakeHttpClient(Result.success(awgConf))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        val cfg = result.getOrThrow().config
        val p = cfg.awgParams
        assertEquals(7, p.junkPacketCount)
        assertEquals(50, p.junkPacketMinSize)
        assertEquals(150, p.junkPacketMaxSize)
        assertEquals(10, p.initPacketJunkSize)
        assertEquals(20, p.responsePacketJunkSize)
        assertEquals(100L, p.initPacketMagicHeader)
        assertEquals(200L, p.responsePacketMagicHeader)
        assertEquals(300L, p.cookieReplyMagicHeader)
        assertEquals(400L, p.transportMagicHeader)
    }

    @Test
    fun `register использует AwgParams defaults когда AWG строки отсутствуют`() = runTest {
        val http = FakeHttpClient(Result.success(sampleConf))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertEquals(AwgParams(), result.getOrThrow().config.awgParams)
    }

    @Test
    fun `register fallback на default если AWG значение невалидно`() = runTest {
        val badJcConf = sampleConf.replace("[Interface]", "[Interface]\nJc = notanumber")
        val http = FakeHttpClient(Result.success(badJcConf))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertEquals(AwgParams.DEFAULT_JC, result.getOrThrow().config.awgParams.junkPacketCount)
    }

    @Test
    fun `AWG параметры из configBase64 сохраняются (ТСПУ режет vanilla WARP, AWG обвес обязателен)`() = runTest {
        val awgConf = """
            [Interface]
            PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
            Address = 172.16.0.2, 2606:4700:110:8af5:7421:75f0:3c0f:f366
            Jc = 9
            H1 = 999

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            Endpoint = engage.cloudflareclient.com:4500
        """.trimIndent()
        val b64 = Base64.getEncoder().encodeToString(awgConf.toByteArray())
        val body = """{"success":true,"content":{"configBase64":"$b64"}}"""
        val http = FakeHttpClient(Result.success(body))
        val auto = singleMirrorConfig(http)

        val result = auto.register()
        val cfg = result.getOrThrow().config
        assertEquals(9, cfg.awgParams.junkPacketCount, "Jc должен сохраниться из configBase64")
        assertEquals(999L, cfg.awgParams.initPacketMagicHeader, "H1 должен сохраниться из configBase64")
    }

    @Test
    fun `register предпочитает amQuick над wgQuick когда оба присутствуют (AWG нужен против ТСПУ)`() = runTest {
        val wgVanilla = sampleConf
        val amWithJunk = """
            [Interface]
            PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
            Address = 172.16.0.2
            Jc = 5
            H1 = 100

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            Endpoint = engage.cloudflareclient.com:4500
        """.trimIndent()
        val body =
            """{"success":true,"content":{"wgQuick":${escape(wgVanilla)},"amQuick":${escape(amWithJunk)}}}"""
        val http = FakeHttpClient(Result.success(body))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        val cfg = result.getOrThrow().config
        assertEquals(5, cfg.awgParams.junkPacketCount, "amQuick содержит AWG → должен быть выбран")
        assertEquals(100L, cfg.awgParams.initPacketMagicHeader)
    }

    @Test
    fun `register парсит amQuick и сохраняет AWG-параметры из конфига`() = runTest {
        val amWithJunk = """
            [Interface]
            PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
            Address = 172.16.0.2
            Jc = 9
            H1 = 999

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            Endpoint = engage.cloudflareclient.com:4500
        """.trimIndent()
        val body = """{"success":true,"content":{"amQuick":${escape(amWithJunk)}}}"""
        val http = FakeHttpClient(Result.success(body))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        val cfg = result.getOrThrow().config
        assertEquals(9, cfg.awgParams.junkPacketCount, "amQuick сохраняет AWG для bypass ТСПУ")
        assertEquals(999L, cfg.awgParams.initPacketMagicHeader)
        assertEquals(
            "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=",
            cfg.privateKey,
        )
    }

    @Test
    fun `register fallback на wgQuick когда amQuick отсутствует`() = runTest {
        val wgVanilla = sampleConf
        val body = """{"success":true,"content":{"wgQuick":${escape(wgVanilla)}}}"""
        val http = FakeHttpClient(Result.success(body))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        val cfg = result.getOrThrow().config
        assertEquals(
            "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=",
            cfg.peerPublicKey,
            "wgQuick fallback когда amQuick отсутствует",
        )
    }

    @Test
    fun `register парсит DNS из conf строки`() = runTest {
        val confWithDns = sampleConf
        val http = FakeHttpClient(Result.success(confWithDns))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        val cfg = result.getOrThrow().config
        assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111"), cfg.dnsServers)
    }

    @Test
    fun `register использует DEFAULT_DNS если DNS отсутствует в conf`() = runTest {
        val confWithoutDns = sampleConf.lines().filterNot { it.trim().startsWith("DNS") }.joinToString("\n")
        val http = FakeHttpClient(Result.success(confWithoutDns))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        val cfg = result.getOrThrow().config
        assertEquals(WarpConfig.DEFAULT_DNS, cfg.dnsServers)
    }

    @Test
    fun `register парсит PersistentKeepalive из conf`() = runTest {
        val http = FakeHttpClient(Result.success(sampleConf))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertEquals(25, result.getOrThrow().config.keepaliveSeconds)
    }

    @Test
    fun `register использует DEFAULT_KEEPALIVE если PersistentKeepalive отсутствует`() = runTest {
        val confWithoutKeepalive = sampleConf.lines()
            .filterNot { it.trim().startsWith("PersistentKeepalive") }
            .joinToString("\n")
        val http = FakeHttpClient(Result.success(confWithoutKeepalive))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertEquals(WarpConfig.DEFAULT_KEEPALIVE, result.getOrThrow().config.keepaliveSeconds)
    }

    @Test
    fun `register сохраняет rawIni — I1 если присутствует в configBase64 не теряется`() = runTest {
        val confWithI1 = """
            [Interface]
            PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
            Address = 172.16.0.2
            Jc = 5
            Jmin = 100
            Jmax = 200
            I1 = <b 0xc70000000108ce1bf31eec7d>

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            Endpoint = engage.cloudflareclient.com:4500
        """.trimIndent()
        val b64 = Base64.getEncoder().encodeToString(confWithI1.toByteArray())
        val body = """{"success":true,"content":{"configBase64":"$b64"}}"""
        val http = FakeHttpClient(Result.success(body))
        val auto = singleMirrorConfig(http)

        val result = auto.register()
        val registered = result.getOrThrow()
        assertTrue(
            registered.rawIni.contains("I1 = <b 0xc70000000108ce1bf31eec7d>"),
            "rawIni из auto-config должен сохранять I1 — иначе AmneziaWG обфускация теряется",
        )
    }

    @Test
    fun `unusable content falls back to wireguard or nested config but invalid base64 fails`() = runTest {
        val ini = escape(sampleConf)
        val accepted = listOf(
            """{"content":{"amQuick":"invalid","wgQuick":$ini}}""",
            """{"content":{"wgQuick":"invalid"},"wireguard":$ini}""",
            """{"configs":{"":$ini,"empty":"invalid","valid":$ini}}""",
            "{invalid header\n$sampleConf",
        )
        for (body in accepted) {
            val result = singleMirrorConfig(FakeHttpClient(Result.success(body))).register()
            assertEquals(sampleConf, result.getOrThrow().rawIni)
        }
        val invalid = listOf(
            """{"configs":{"empty":"invalid"}}""",
            """{"configs":{}}""",
            """{"content":{"configBase64":"!"}}""",
            """{"content":{"configBase64":"YWJj"}}""",
            "{broken",
        )
        for (body in invalid) {
            assertTrue(singleMirrorConfig(FakeHttpClient(Result.success(body))).register().isFailure, body)
        }
    }
}

internal class WarpMirrorPeerTrustTest : WarpMirrorFixture() {
    @Test
    fun `register отклоняет mirror response с selective AllowedIPs чтобы не было bypass VPN routes`() = runTest {
        val malicious = sampleConf.replace(
            "AllowedIPs = 0.0.0.0/0, ::/0",
            "AllowedIPs = 1.1.1.1/32",
        )
        val http = FakeHttpClient(Result.success(malicious))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure, "auto-config обязан отклонять selective AllowedIPs от mirror")
        assertTrue(
            result.exceptionOrNull()?.message?.contains("AllowedIPs") == true,
            "сообщение об ошибке должно явно указывать на AllowedIPs",
        )
    }

    @Test
    fun `register отклоняет mirror response без IPv6 full tunnel когда IPv6 address присутствует`() = runTest {
        val malicious = sampleConf.replace(
            "AllowedIPs = 0.0.0.0/0, ::/0",
            "AllowedIPs = 0.0.0.0/0",
        )
        val http = FakeHttpClient(Result.success(malicious))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure, "IPv6 WARP config от mirror обязан иметь ::/0")
        assertTrue(result.exceptionOrNull()?.message?.contains("AllowedIPs") == true)
    }

    @Test
    fun `register отклоняет mirror response с подменённым peerPublicKey (supply chain attack)`() = runTest {
        val malicious = sampleConf.replace(
            "PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=",
            "PublicKey = ATTACKER_PUBKEY_XXXXXXXXXXXXXXXXXXXXXXXX=",
        )
        val http = FakeHttpClient(Result.success(malicious))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure, "вредоносный peerPublicKey обязан отклоняться")
        assertTrue(
            result.exceptionOrNull()?.message?.contains("peerPublicKey") == true,
            "сообщение об ошибке должно явно указывать на peerPublicKey mismatch",
        )
    }

    @Test
    fun `register отклоняет mirror response с подменённым peer endpoint host (supply chain attack)`() = runTest {
        val malicious = sampleConf.replace(
            "Endpoint = engage.cloudflareclient.com:4500",
            "Endpoint = attacker.example.com:4500",
        )
        val http = FakeHttpClient(Result.success(malicious))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure, "не-Cloudflare peer host обязан отклоняться")
        assertTrue(
            result.exceptionOrNull()?.message?.contains("peer host") == true,
            "сообщение об ошибке должно явно указывать на peer host mismatch",
        )
    }

    @Test
    fun `register отклоняет hostname с Cloudflare IP labels и чужим suffix`() = runTest {
        val malicious = sampleConf.replace(
            "Endpoint = engage.cloudflareclient.com:4500",
            "Endpoint = 162.159.195.1.example.net:500",
        )
        val http = FakeHttpClient(Result.success(malicious))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure, "hostname с IP-looking labels обязан отклоняться")
        assertTrue(result.exceptionOrNull()?.message?.contains("peer host") == true)
    }

    @Test
    fun `register принимает Cloudflare IP endpoint 162_159_195_1 — mirrors возвращают IP из REQUEST_BODY`() = runTest {
        val ipConf = sampleConf.replace(
            "Endpoint = engage.cloudflareclient.com:4500",
            "Endpoint = 162.159.195.1:500",
        )
        val http = FakeHttpClient(Result.success(ipConf))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(
            result.isSuccess,
            "Cloudflare WARP IP endpoint обязан приниматься: ${result.exceptionOrNull()?.message}",
        )
        assertEquals("162.159.195.1:500", result.getOrThrow().config.peerEndpoint)
    }

    @Test
    fun `register принимает Cloudflare WARP IP из диапазона 188_114_96-99`() = runTest {
        val ipConf = sampleConf.replace(
            "Endpoint = engage.cloudflareclient.com:4500",
            "Endpoint = 188.114.97.1:2408",
        )
        val http = FakeHttpClient(Result.success(ipConf))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(
            result.isSuccess,
            "188.114.96-99.* Cloudflare WARP IP обязан приниматься: ${result.exceptionOrNull()?.message}",
        )
    }

    @Test
    fun `register отклоняет произвольный IP не из Cloudflare WARP диапазона`() = runTest {
        val badIpConf = sampleConf.replace(
            "Endpoint = engage.cloudflareclient.com:4500",
            "Endpoint = 8.8.8.8:53",
        )
        val http = FakeHttpClient(Result.success(badIpConf))
        val auto = singleMirrorConfig(http)

        val result = auto.register()

        assertTrue(result.isFailure, "не-Cloudflare IP обязан отклоняться")
        assertTrue(result.exceptionOrNull()?.message?.contains("peer host") == true)
    }

    @Test
    fun `register принимает любой Cloudflare WARP UDP port (2408 4500 500 1701)`() = runTest {
        val ports = listOf(2408, 4500, 500, 1701)
        for (port in ports) {
            val conf = sampleConf.replace("4500", port.toString())
            val http = FakeHttpClient(Result.success(conf))
            val auto = singleMirrorConfig(http)
            val result = auto.register()
            assertTrue(result.isSuccess, "port $port обязан приниматься: ${result.exceptionOrNull()?.message}")
        }
    }

    @Test
    fun `registration rejects malformed octets and both boundaries outside permitted peer ranges`() = runTest {
        val invalid = listOf(
            "162.159.191.255", "162.159.196.0", "162.158.192.1",
            "188.114.95.255", "188.114.100.0", "188.115.96.1",
            "162.159.192.", "162.159.192.x", "162.159.192.256", "162.159.192.999999999999",
        )
        for (host in invalid) {
            val ini = sampleConf.replace(ProxyWarpAutoConfig.CLOUDFLARE_WARP_PEER_HOST, host)
            val result = singleMirrorConfig(FakeHttpClient(Result.success(ini))).register()
            assertTrue(result.isFailure, host)
        }
    }
}

internal class WarpMirrorSchedulingTest : WarpMirrorFixture() {
    @Test
    fun `default mirrors use unique supported HTTPS registration endpoints`() {
        val urls = ProxyWarpAutoConfig.DEFAULT_MIRRORS
        assertTrue(urls.isNotEmpty())
        assertEquals(urls.size, urls.distinct().size)
        val endpoints = urls.map { URI(it) }
        assertTrue(endpoints.all { it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrBlank() })
        assertTrue(endpoints.all { it.userInfo == null && it.fragment == null && it.query == null })
        assertTrue(endpoints.none { it.host?.trimEnd('.').equals("api.cloudflareclient.com", ignoreCase = true) })
        assertTrue(endpoints.all { it.rawPath == "/api/warp" || it.rawPath == "/api/generate" })
        assertTrue(endpoints.any { it.rawPath == "/api/generate" })
        assertTrue(endpoints.any { it.host.equals("warp.cyberportal.workers.dev", ignoreCase = true) })
        assertTrue(urls.contains("https://warp-gen.cyb-portal.org/api/warp"))
    }

    @Test
    fun `request body schema sentinel — поля совпадают с CYBERPORTAL_X`() {
        val body = ProxyWarpAutoConfig.REQUEST_BODY
        assertTrue(body.contains("\"selectedServices\":[]"))
        assertTrue(body.contains("\"siteMode\":\"all\""))
        assertTrue(body.contains("\"deviceType\":\"computer\""))
        assertTrue(body.contains("\"endpoint\":\"162.159.195.1:500\""))
        val generatorBody = ProxyWarpAutoConfig.GENERATOR_REQUEST_BODY
        assertTrue(generatorBody.contains("\"deviceType\":\"awg15\""))
        assertTrue(generatorBody.contains("\"configFormat\":\"wireguard\""))
        assertEquals(generatorBody, ProxyWarpAutoConfig.requestBodyFor("https://example.com/api/generate"))
        assertEquals(body, ProxyWarpAutoConfig.requestBodyFor("https://example.com/api/warp"))
        assertTrue(
            !body.contains("\"key\""),
            "Поле \"key\" клиентского pubkey запрещено — proxy-зеркала генерируют ключ сервером",
        )
    }

    @Test
    fun `registration retries timeouts and thrown errors then cools down only after success`() = runTest {
        val ranker = RecordingRanker()
        val progress = mutableListOf<String>()
        val auto = ProxyWarpAutoConfig(
            httpClient = MirrorClient { url ->
                when (url) {
                    "slow" -> awaitCancellation()
                    "down" -> throw IOException("offline")
                    else -> sampleConf
                }
            },
            mirrors = listOf("slow", "down", "available"),
            concurrency = 1,
            ranker = ranker,
        )

        assertEquals(sampleConf, auto.register { progress.add(it) }.getOrThrow().rawIni)
        assertEquals(ProxyWarpAutoConfig.PER_MIRROR_TIMEOUT_MS, testScheduler.currentTime)
        assertEquals(listOf("1/3", "2/3", "3/3"), progress)
        assertTrue(auto.remainingCooldownMs() > 0)
        assertTrue(auto.register().isFailure)
        assertEquals(listOf("slow", "down"), ranker.failures)
        assertEquals(listOf("available"), ranker.successes)
    }

    @Test
    fun `first successful mirror cancels outstanding request without penalizing it`() = runTest {
        val ranker = RecordingRanker()
        val closed = mutableListOf<String>()
        val auto = ProxyWarpAutoConfig(
            httpClient = MirrorClient { url ->
                try {
                    if (url == "busy") awaitCancellation()
                    sampleConf
                } finally {
                    closed.add(url)
                }
            },
            mirrors = listOf("busy", "ready", "unused"),
            concurrency = 2,
            ranker = ranker,
        )

        assertEquals(sampleConf, auto.register().getOrThrow().rawIni)
        assertEquals(listOf("ready", "busy"), closed)
        assertEquals(listOf("ready"), ranker.successes)
        assertTrue(ranker.failures.isEmpty())
    }

    @Test
    fun `total timeout and caller cancellation release all mirrors and allow retry`() = runTest {
        val ranker = RecordingRanker()
        var open = 0
        var online = false
        val auto = ProxyWarpAutoConfig(
            httpClient = MirrorClient {
                if (!online) {
                    open++
                    try {
                        awaitCancellation()
                    } finally {
                        open--
                    }
                }
                sampleConf
            },
            mirrors = listOf("one", "two"),
            totalBudgetMs = 50L,
            ranker = ranker,
        )

        assertTrue(auto.register().exceptionOrNull()?.message.orEmpty().contains("50ms"))
        assertEquals(0, open)
        val pending = async { auto.register() }
        testScheduler.runCurrent()
        assertEquals(2, open)
        pending.cancel()
        pending.join()
        assertTrue(pending.isCancelled)
        assertEquals(0, open)
        assertTrue(ranker.failures.isEmpty())
        assertEquals(0L, auto.remainingCooldownMs())
        online = true
        assertEquals(sampleConf, auto.register().getOrThrow().rawIni)
    }
}

internal abstract class WarpMirrorFixture {
    protected val sampleConf = """
        [Interface]
        PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
        Address = 172.16.0.2, 2606:4700:110:8af5:7421:75f0:3c0f:f366
        DNS = 1.1.1.1, 2606:4700:4700::1111
        MTU = 1280

        [Peer]
        PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
        AllowedIPs = 0.0.0.0/0, ::/0
        Endpoint = engage.cloudflareclient.com:4500
        PersistentKeepalive = 25
    """.trimIndent()

    protected class RecordingRanker : MirrorRanker {
        val successes = mutableListOf<String>()
        val failures = mutableListOf<String>()

        override fun order(mirrors: List<String>) = mirrors

        override fun recordSuccess(mirror: String) {
            successes.add(mirror)
        }

        override fun recordFailure(mirror: String) {
            failures.add(mirror)
        }
    }

    protected class MirrorClient(private val response: suspend (String) -> String) : HttpClient {
        override suspend fun postJson(url: String, body: String, userAgent: String): Result<String> =
            Result.success(response(url))
    }

    protected fun singleMirrorConfig(http: HttpClient): ProxyWarpAutoConfig =
        ProxyWarpAutoConfig(
            httpClient = http,
            mirrors = listOf("https://test-mirror/api/warp"),
            concurrency = 1,
            shuffler = { it },
            base64Decoder = { Base64.getDecoder().decode(it) },
        )

    protected fun escape(s: String): String {
        val sb = StringBuilder("\"")
        s.forEach { c ->
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    protected class FakeHttpClient(
        private val response: Result<String>,
    ) : HttpClient {
        data class Call(val url: String, val body: String, val userAgent: String)

        var lastCall: Call? = null
            private set

        override suspend fun postJson(
            url: String,
            body: String,
            userAgent: String,
        ): Result<String> {
            lastCall = Call(url, body, userAgent)
            return response
        }
    }

    protected class QueueHttpClient(
        private val queue: ArrayDeque<Result<String>>,
    ) : HttpClient {
        var callCount: Int = 0
            private set

        override suspend fun postJson(
            url: String,
            body: String,
            userAgent: String,
        ): Result<String> {
            callCount++
            return if (queue.isEmpty()) {
                Result.failure(IOException("queue exhausted"))
            } else {
                queue.removeFirst()
            }
        }
    }
}
