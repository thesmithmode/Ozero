package ru.ozero.singboxsubscription

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.net.SocketTimeoutException
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RawUpdaterTest : RawUpdaterTestFixture() {
    @Test
    fun `seeded groups refresh and keep cached profiles on empty replies`() = runBlocking {
        val existingUrl = server.url("/existing").toString()
        val newUrl = server.url("/new").toString()
        groupDao.groups.add(SubscriptionGroup(id = 1, name = "Old", subscriptionUrl = existingUrl, isBuiltin = true))
        val presets = listOf(
            GroupSeeder.PresetGroup("Existing", existingUrl),
            GroupSeeder.PresetGroup("New", newUrl),
        )
        val seeder = GroupSeeder(groupDao)
        seeder.seedPresets(presets)
        seeder.seedPresets(presets)
        assertEquals(2, groupDao.groups.size)
        val existing = groupDao.getByUrl(existingUrl)!!
        val added = groupDao.getByUrl(newUrl)!!
        server.enqueue(MockResponse().setBody(vless1))
        server.enqueue(MockResponse().setBody(vless2))
        assertEquals(1, rawUpdater.refresh(existing).getOrThrow())
        assertEquals(1, rawUpdater.refresh(added).getOrThrow())
        val before = profileDao.profiles.toList()
        assertEquals(setOf(existing.id, added.id), before.map { it.groupId }.toSet())
        server.enqueue(MockResponse().setBody(""))
        assertTrue(rawUpdater.refresh(groupDao.getById(existing.id)!!).isFailure)
        assertEquals(before, profileDao.profiles)
    }

    @Test
    fun `refresh keeps modern profile ids across aliases and skips rejected entries`() = runBlocking {
        val tuic = "tuic://12345678-1234-1234-1234-123456789abc:secret@tuic.example:443"
        val first = "$tuic?sni=first.example"
        val second = "$tuic?sni=second.example"
        val any = "anytls://secret@any.example:443"
        val invalid = "hy2://secret@hy.example:443?insecure=1"
        val g = group()
        server.enqueue(MockResponse().setBody("$first#A\n$second#B\n$any#C\n$invalid"))
        assertEquals(3, rawUpdater.refresh(g).getOrThrow())
        val ids = profileDao.profiles.associate { it.name to it.id }
        assertEquals(3, ids.values.toSet().size)

        server.enqueue(MockResponse().setBody("$any#NewC\n$second#NewB\n$first#NewA\n$first#Alias"))
        assertEquals(3, rawUpdater.refresh(g).getOrThrow())
        assertEquals(ids.mapKeys { "New${it.key}" }, profileDao.profiles.associate { it.name to it.id })

        val cached = profileDao.profiles.toList()
        server.enqueue(MockResponse().setBody(invalid))
        assertTrue(rawUpdater.refresh(g).isFailure)
        assertEquals(SubscriptionRefreshErrorCode.NO_PROFILES, groupDao.getById(g.id)?.lastRefreshErrorCode)
        assertEquals(cached, profileDao.profiles)
    }

    @Test
    fun `should fetch raw links and insert profiles`() = runBlocking {
        server.enqueue(MockResponse().setBody("$vless1\n$vless2"))
        val g = group()

        val result = rawUpdater.refresh(g)

        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrNull())
        assertEquals(2, profileDao.profiles.size)
        assertTrue(profileDao.profiles.all { it.groupId == g.id })
        assertEquals("mihomo/1.19.23", server.takeRequest().getHeader("User-Agent"))
    }

    @Test
    fun `should cap huge raw subscriptions before replacing group profiles`() = runBlocking {
        val links = (1..2_001).joinToString("\n") { index ->
            "vless://12345678-1234-1234-1234-${index.toString().padStart(12, '0')}" +
                "@s$index.example.com:443?type=tcp&security=none#S$index"
        }
        server.enqueue(MockResponse().setBody(links))
        val g = group()

        val result = rawUpdater.refresh(g)

        assertTrue(result.isSuccess)
        assertEquals(2_000, result.getOrNull())
        assertEquals(2_000, profileDao.profiles.size)
    }

    @Test
    fun `should reject oversized subscription body before replacing group profiles`() = runBlocking {
        val existing = ru.ozero.singboxroom.entity.ProxyProfile(
            id = 9L,
            groupId = 1L,
            name = "Existing",
            beanBlob = byteArrayOf(1),
            protocolType = RawUpdater.PROTOCOL_VLESS,
        )
        profileDao.profiles.add(existing)
        server.enqueue(
            MockResponse()
                .setBody("x")
                .setHeader("Content-Length", 16L * 1024 * 1024 + 1),
        )
        val g = group()

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertEquals(listOf(existing), profileDao.profiles)
    }

    @Test
    fun `should fetch clash yaml and insert profiles`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                proxies:
                  - name: Clash VLESS
                    type: vless
                    server: vless.example.com
                    port: 443
                    uuid: cccccccc-3333-3333-3333-cccccccccccc
                    network: ws
                    tls: true
                    servername: sni.example.com
                    ws-opts:
                      path: /ws
                      headers:
                        Host: host.example.com
                  - name: Clash VMess
                    type: vmess
                    server: vmess.example.com
                    port: 8443
                    uuid: dddddddd-4444-4444-4444-dddddddddddd
                    alterId: 0
                    cipher: auto
                """.trimIndent(),
            ),
        )
        val g = group()

        val result = rawUpdater.refresh(g)

        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrNull())
        assertEquals(listOf("Clash VLESS", "Clash VMess"), profileDao.profiles.map { it.name })
    }

    @Test
    fun `should fetch base64 bundle and insert profiles`() = runBlocking {
        val encoded = Base64.getEncoder()
            .withoutPadding()
            .encodeToString("$vless1\n$vless2".toByteArray())
        server.enqueue(MockResponse().setBody(encoded))
        val g = group()

        val result = rawUpdater.refresh(g)

        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrNull())
    }

    @Test
    fun `should replace existing profiles on refresh`() = runBlocking {
        server.enqueue(MockResponse().setBody(vless1))
        val g = group()
        profileDao.profiles.add(
            ru.ozero.singboxroom.entity.ProxyProfile(
                id = 99L, groupId = g.id, name = "Old",
                beanBlob = byteArrayOf(1, 2), protocolType = 0,
            ),
        )

        rawUpdater.refresh(g)

        assertEquals(1, profileDao.profiles.size)
        assertTrue(profileDao.profiles.none { it.id == 99L })
    }

    @Test
    fun `should parse Subscription-Userinfo header and update group metadata`() = runBlocking {
        server.enqueue(
            MockResponse()
                .addHeader("Subscription-Userinfo", "upload=100; download=200; total=1000; expire=1800000000")
                .setBody(vless1),
        )
        val g = group()

        rawUpdater.refresh(g)

        val updated = groupDao.groups.first { it.id == g.id }
        assertEquals(1800000000L, updated.expiryDate)
        assertEquals(700L, updated.bytesRemaining)
    }

    @Test
    fun `should clamp negative remaining bytes from Subscription-Userinfo`() = runBlocking {
        server.enqueue(
            MockResponse()
                .addHeader("Subscription-Userinfo", "upload=700; download=500; total=1000; expire=1800000000")
                .setBody(vless1),
        )
        val g = group()

        rawUpdater.refresh(g)

        val updated = groupDao.groups.first { it.id == g.id }
        assertEquals(1200L, updated.bytesUsed)
        assertEquals(0L, updated.bytesRemaining)
    }

    @Test
    fun `should saturate combined usage when separate counters both fit`() = runBlocking {
        val g = group()
        server.enqueue(
            MockResponse().setBody(vless1)
                .addHeader("Subscription-Userinfo", "upload=${Long.MAX_VALUE}; download=7; total=100"),
        )

        assertEquals(1, rawUpdater.refresh(g).getOrThrow())

        val updated = groupDao.getById(g.id)!!
        assertEquals(Long.MAX_VALUE, updated.bytesUsed)
        assertEquals(0L, updated.bytesRemaining)
    }

    @Test
    fun `should preserve traffic metadata when the header has no valid quota fields`() = runBlocking {
        val g = group().copy(bytesUsed = 11L, bytesRemaining = 22L, expiryDate = 33L)
        groupDao.update(g)
        server.enqueue(
            MockResponse().setBody(vless1)
                .addHeader("Subscription-Userinfo", "plan=2; download=9223372036854775808"),
        )

        assertEquals(1, rawUpdater.refresh(g).getOrThrow())

        val updated = groupDao.getById(g.id)!!
        assertEquals(11L, updated.bytesUsed)
        assertEquals(22L, updated.bytesRemaining)
        assertEquals(33L, updated.expiryDate)
    }

    @Test
    fun `should preserve group traffic metadata when Subscription-Userinfo is absent`() = runBlocking {
        server.enqueue(MockResponse().setBody(vless1))
        val g = group().copy(bytesUsed = 11L, bytesRemaining = 22L, expiryDate = 33L)
        groupDao.groups.clear()
        groupDao.groups.add(g)

        rawUpdater.refresh(g)

        val updated = groupDao.groups.first { it.id == g.id }
        assertEquals(11L, updated.bytesUsed)
        assertEquals(22L, updated.bytesRemaining)
        assertEquals(33L, updated.expiryDate)
    }

    @Test
    fun `should deduplicate identical unnamed links and use fallback server name`() = runBlocking {
        val unnamed =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443?type=tcp&security=none"
        server.enqueue(MockResponse().setBody("$unnamed\n$unnamed"))
        val g = group()

        rawUpdater.refresh(g)

        assertEquals(listOf("Server 1"), profileDao.profiles.map { it.name })
    }

    @Test
    fun `protocolTypeOf maps all supported bean classes and defaults unknown to VLESS`() {
        assertEquals(RawUpdater.PROTOCOL_VLESS, RawUpdater.protocolTypeOf(VLESSBean()))
        assertEquals(RawUpdater.PROTOCOL_VMESS, RawUpdater.protocolTypeOf(VMessBean()))
        assertEquals(RawUpdater.PROTOCOL_TROJAN, RawUpdater.protocolTypeOf(TrojanBean()))
        assertEquals(RawUpdater.PROTOCOL_SHADOWSOCKS, RawUpdater.protocolTypeOf(ShadowsocksBean()))
        assertEquals(
            RawUpdater.PROTOCOL_VLESS,
            RawUpdater.protocolTypeOf(object : ru.ozero.singboxfmt.AbstractBean() {}),
        )
    }

    @Test
    fun `should persist successful refresh status`() = runBlocking {
        val before = System.currentTimeMillis()
        server.enqueue(MockResponse().setBody(vless1))
        val g = group().copy(lastRefreshErrorCode = SubscriptionRefreshErrorCode.NETWORK)
        groupDao.update(g)

        rawUpdater.refresh(g)

        val updated = groupDao.groups.first { it.id == g.id }
        assertTrue(updated.lastUpdated >= before)
        assertTrue(updated.lastAttemptAt >= before)
        assertEquals(null, updated.lastRefreshErrorCode)
        assertEquals(1, updated.lastServerCount)
        assertEquals(1L, updated.refreshGeneration)
    }

    @Test
    fun `transient failure classifier does not retry unsupported refresh`() {
        assertTrue(isTransientSubscriptionRefreshFailure(SocketTimeoutException("timeout")))
        assertFalse(isTransientSubscriptionRefreshFailure(IllegalArgumentException("unsupported")))
    }
}
