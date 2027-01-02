package ru.ozero.singboxsubscription

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.jupiter.api.Test
import ru.ozero.singboxsubscription.parser.RawShareLinksParser
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RawUpdaterIdentityTest : RawUpdaterTestFixture() {
    @Test
    fun `should preserve profile ids across refresh by userOrder`() = runBlocking {
        server.enqueue(MockResponse().setBody("$vless1\n$vless2"))
        val g = group()

        rawUpdater.refresh(g)
        val firstIds = profileDao.profiles.sortedBy { it.userOrder }.map { it.id }

        server.enqueue(MockResponse().setBody("$vless1\n$vless2"))
        rawUpdater.refresh(g)
        val secondIds = profileDao.profiles.sortedBy { it.userOrder }.map { it.id }

        assertEquals(firstIds, secondIds)
    }

    @Test
    fun `should preserve profile ids across refresh when server order changes`() = runBlocking {
        server.enqueue(MockResponse().setBody("$vless1\n$vless2"))
        val g = group()

        rawUpdater.refresh(g)
        val firstIds = profileDao.profiles.sortedBy { it.name }.map { it.id }

        server.enqueue(MockResponse().setBody("$vless2\n$vless1"))
        rawUpdater.refresh(g)
        val secondIds = profileDao.profiles.sortedBy { it.name }.map { it.id }

        assertEquals(firstIds, secondIds)
    }

    @Test
    fun `should preserve profile ids when runtime fields changed on refresh`() = runBlocking {
        server.enqueue(MockResponse().setBody(vless1))
        val g = group()

        rawUpdater.refresh(g)
        val firstProfile = profileDao.profiles.first()
        val firstId = firstProfile.id

        server.enqueue(MockResponse().setBody(vless1RotatedRuntime))
        rawUpdater.refresh(g)
        val secondId = profileDao.profiles.first().id

        assertEquals(firstId, secondId)
        assertTrue(!firstProfile.beanBlob.contentEquals(profileDao.profiles.first().beanBlob))
    }

    @Test
    fun `should preserve profile id when subscription renames same server`() = runBlocking {
        val renamed =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443?type=tcp&security=none#Renamed"
        server.enqueue(MockResponse().setBody(vless1))
        val g = group()

        rawUpdater.refresh(g)
        val first = profileDao.profiles.single()

        server.enqueue(MockResponse().setBody(renamed))
        rawUpdater.refresh(g)
        val second = profileDao.profiles.single()

        assertEquals(first.id, second.id)
        assertEquals("Renamed", second.name)
    }

    @Test
    fun `should preserve profile latency when matched server refreshes`() = runBlocking {
        server.enqueue(MockResponse().setBody(vless1))
        val g = group()

        rawUpdater.refresh(g)
        val first = profileDao.profiles.single()
        profileDao.profiles[0] = first.copy(latencyMs = 123)

        server.enqueue(MockResponse().setBody(vless1RotatedRuntime))
        rawUpdater.refresh(g)

        val refreshed = profileDao.profiles.single()
        assertEquals(first.id, refreshed.id)
        assertEquals(123, refreshed.latencyMs)
        assertTrue(!first.beanBlob.contentEquals(refreshed.beanBlob))
    }

    @Test
    fun manualVpnRefreshPreservesLastUsableSubscription() = runBlocking {
        val profile = """
            {"endpoints":[{"type":"ikev2-client","server":"192.0.2.1","server_port":500,
            "remote_id":"vpn.example.org","username":"user","password":"password"}]}
        """.trimIndent()
        assertEquals(7, RawUpdater.protocolTypeOf(RawShareLinksParser.parse(profile).single()))
        val g = group()
        server.enqueue(MockResponse().setBody(vless1))
        rawUpdater.refresh(g)
        val first = profileDao.profiles.single()

        for (body in listOf(profile, Base64.getEncoder().encodeToString(profile.toByteArray()))) {
            server.enqueue(MockResponse().setBody(body))
            assertTrue(rawUpdater.refresh(g).isFailure)
            assertEquals(first, profileDao.profiles.single())
            assertEquals(
                SubscriptionRefreshErrorCode.NO_PROFILES,
                groupDao.groups.first { it.id == g.id }.lastRefreshErrorCode,
            )
        }
    }

    @Test
    fun `unsupported-only refresh keeps last usable subscription`() = runBlocking {
        val unsupported =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443" +
                "?type=xhttp&security=none#Unsupported"
        val g = group()
        server.enqueue(MockResponse().setBody(vless1))
        rawUpdater.refresh(g)
        val first = profileDao.profiles.single()

        server.enqueue(MockResponse().setBody(unsupported))
        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertEquals(first, profileDao.profiles.single())
        assertEquals(
            SubscriptionRefreshErrorCode.NO_PROFILES,
            groupDao.groups.first { it.id == g.id }.lastRefreshErrorCode,
        )
    }

    @Test
    fun `should not reuse the same existing id for duplicate stable matches`() = runBlocking {
        val duplicate1 =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup.example.com:443?type=tcp&security=none#Dup"
        val duplicate2 =
            "vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@dup.example.com:443?type=tcp&security=none#Dup"
        server.enqueue(MockResponse().setBody("$duplicate1\n$duplicate2"))
        val g = group()

        profileDao.profiles.add(
            ru.ozero.singboxroom.entity.ProxyProfile(
                id = 77L,
                groupId = g.id,
                name = "Dup",
                beanBlob = ru.ozero.singboxfmt.KryoSerializer.serialize(
                    RawShareLinksParser.parse(duplicate1).single(),
                ),
                protocolType = RawUpdater.PROTOCOL_VLESS,
            ),
        )

        rawUpdater.refresh(g)

        val ids = profileDao.profiles.map { it.id }
        assertEquals(2, profileDao.profiles.size)
        assertEquals(2, ids.toSet().size)
        assertTrue(profileDao.profiles.any { it.id == 77L })
    }

    @Test
    fun `should preserve duplicate server ids by credentials when provider reorders rows`() = runBlocking {
        val duplicateA =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup.example.com:443?type=tcp&security=none#First"
        val duplicateB =
            "vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@dup.example.com:443?type=tcp&security=none#Second"
        server.enqueue(MockResponse().setBody("$duplicateA\n$duplicateB"))
        val g = group()

        rawUpdater.refresh(g)
        val firstByName = profileDao.profiles.associateBy { it.name }
        val firstAId = firstByName.getValue("First").id
        val firstBId = firstByName.getValue("Second").id

        server.enqueue(MockResponse().setBody("$duplicateB\n$duplicateA"))
        rawUpdater.refresh(g)
        val secondByName = profileDao.profiles.associateBy { it.name }

        assertEquals(firstAId, secondByName.getValue("First").id)
        assertEquals(firstBId, secondByName.getValue("Second").id)
    }

    @Test
    fun `should preserve duplicate server ids by transport when provider reorders rows`() = runBlocking {
        val ws =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup.example.com:443" +
                "?type=ws&security=tls&sni=ws.example.com&host=front.example.com&path=/ws#WS"
        val grpc =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup.example.com:443" +
                "?type=grpc&security=tls&sni=grpc.example.com&serviceName=grpc-svc#GRPC"
        server.enqueue(MockResponse().setBody("$ws\n$grpc"))
        val g = group()

        rawUpdater.refresh(g)
        val firstByName = profileDao.profiles.associateBy { it.name }
        val wsId = firstByName.getValue("WS").id
        val grpcId = firstByName.getValue("GRPC").id

        server.enqueue(MockResponse().setBody("$grpc\n$ws"))
        rawUpdater.refresh(g)
        val secondByName = profileDao.profiles.associateBy { it.name }

        assertEquals(wsId, secondByName.getValue("WS").id)
        assertEquals(grpcId, secondByName.getValue("GRPC").id)
    }

    @Test
    fun `should preserve duplicate VLESS ids by flow when provider reorders rows`() = runBlocking {
        val vision =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup.example.com:443" +
                "?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=$realityPublicKey&sid=01#Vision"
        val blankFlow =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup.example.com:443" +
                "?type=tcp&security=reality&pbk=$realityPublicKey&sid=01#Blank"
        server.enqueue(MockResponse().setBody("$vision\n$blankFlow"))
        val g = group()

        rawUpdater.refresh(g)
        val firstByName = profileDao.profiles.associateBy { it.name }
        val visionId = firstByName.getValue("Vision").id
        val blankId = firstByName.getValue("Blank").id

        server.enqueue(MockResponse().setBody("$blankFlow\n$vision"))
        rawUpdater.refresh(g)
        val secondByName = profileDao.profiles.associateBy { it.name }

        assertEquals(visionId, secondByName.getValue("Vision").id)
        assertEquals(blankId, secondByName.getValue("Blank").id)
    }

    @Test
    fun `should preserve duplicate VMess ids by alter id and encryption when provider reorders rows`() = runBlocking {
        val firstOrder =
            """
            {
              "outbounds": [
                {
                  "type": "vmess",
                  "tag": "VMess Auto",
                  "server": "vmess-dup.example.com",
                  "server_port": 443,
                  "uuid": "cccccccc-3333-3333-3333-cccccccccccc",
                  "alter_id": 0,
                  "security": "auto"
                },
                {
                  "type": "vmess",
                  "tag": "VMess AES",
                  "server": "vmess-dup.example.com",
                  "server_port": 443,
                  "uuid": "cccccccc-3333-3333-3333-cccccccccccc",
                  "alter_id": 4,
                  "security": "aes-128-gcm"
                }
              ]
            }
            """.trimIndent()
        val secondOrder =
            """
            {
              "outbounds": [
                {
                  "type": "vmess",
                  "tag": "VMess AES",
                  "server": "vmess-dup.example.com",
                  "server_port": 443,
                  "uuid": "cccccccc-3333-3333-3333-cccccccccccc",
                  "alter_id": 4,
                  "security": "aes-128-gcm"
                },
                {
                  "type": "vmess",
                  "tag": "VMess Auto",
                  "server": "vmess-dup.example.com",
                  "server_port": 443,
                  "uuid": "cccccccc-3333-3333-3333-cccccccccccc",
                  "alter_id": 0,
                  "security": "auto"
                }
              ]
            }
            """.trimIndent()
        server.enqueue(MockResponse().setBody(firstOrder))
        val g = group()

        rawUpdater.refresh(g)
        val firstByName = profileDao.profiles.associateBy { it.name }
        val autoId = firstByName.getValue("VMess Auto").id
        val aesId = firstByName.getValue("VMess AES").id

        server.enqueue(MockResponse().setBody(secondOrder))
        rawUpdater.refresh(g)
        val secondByName = profileDao.profiles.associateBy { it.name }

        assertEquals(autoId, secondByName.getValue("VMess Auto").id)
        assertEquals(aesId, secondByName.getValue("VMess AES").id)
    }

    @Test
    fun `should preserve duplicate VLESS ids by TLS and websocket runtime fields when provider reorders rows`() =
        runBlocking {
            val insecure =
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup.example.com:443" +
                    "?type=ws&security=tls&sni=dup.example.com&host=front.example.com" +
                    "&path=/ws&allowInsecure=1&ed=16&eh=Sec-WebSocket-Protocol#Insecure"
            val strict =
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup.example.com:443" +
                    "?type=ws&security=tls&sni=dup.example.com&host=front.example.com" +
                    "&path=/ws&allowInsecure=0&ed=0&eh=Early#Strict"
            server.enqueue(MockResponse().setBody("$insecure\n$strict"))
            val g = group()

            rawUpdater.refresh(g)
            val firstByName = profileDao.profiles.associateBy { it.name }
            val insecureId = firstByName.getValue("Insecure").id
            val strictId = firstByName.getValue("Strict").id

            server.enqueue(MockResponse().setBody("$strict\n$insecure"))
            rawUpdater.refresh(g)
            val secondByName = profileDao.profiles.associateBy { it.name }

            assertEquals(insecureId, secondByName.getValue("Insecure").id)
            assertEquals(strictId, secondByName.getValue("Strict").id)
        }

    @Test
    fun `should use full identity when existing profiles share same base key`() = runBlocking {
        val ws =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup-existing.example.com:443" +
                "?type=ws&security=tls&sni=dup.example.com&host=front.example.com&path=/ws#WS"
        val grpc =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup-existing.example.com:443" +
                "?type=grpc&security=tls&sni=dup.example.com&serviceName=grpc-svc#GRPC"
        server.enqueue(MockResponse().setBody("$ws\n$grpc"))
        val g = group()

        rawUpdater.refresh(g)
        val firstByName = profileDao.profiles.associateBy { it.name }
        val grpcId = firstByName.getValue("GRPC").id

        server.enqueue(MockResponse().setBody(grpc))
        server.enqueue(MockResponse().setBody(grpc))
        rawUpdater.refresh(g)

        val onlyProfile = profileDao.profiles.single()
        assertEquals("GRPC", onlyProfile.name)
        assertEquals(grpcId, onlyProfile.id)
        assertEquals(3, server.requestCount)
        assertEquals(null, server.takeRequest().getHeader("Cache-Control"))
        assertEquals(null, server.takeRequest().getHeader("Cache-Control"))
        assertEquals("no-cache", server.takeRequest().getHeader("Cache-Control"))
    }

    @Test
    fun `should reuse existing profile by full identity when base key is duplicated in existing data`() =
        runBlocking {
            val g = group()
            val withVisionFlow =
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup-full.example.com:443" +
                    "?type=tcp&security=reality&pbk=$realityPublicKey&sid=01&flow=xtls-rprx-vision#Vision"
            val withNoFlow =
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@dup-full.example.com:443" +
                    "?type=tcp&security=reality&pbk=$realityPublicKey&sid=01#NoFlow"
            val existingVisionProfile = ru.ozero.singboxroom.entity.ProxyProfile(
                groupId = g.id,
                name = "Vision",
                beanBlob = ru.ozero.singboxfmt.KryoSerializer.serialize(
                    RawShareLinksParser.parse(withVisionFlow).single(),
                ),
                protocolType = RawUpdater.PROTOCOL_VLESS,
            )
            val existingNoFlowProfile = ru.ozero.singboxroom.entity.ProxyProfile(
                groupId = g.id,
                name = "NoFlow",
                beanBlob = ru.ozero.singboxfmt.KryoSerializer.serialize(
                    RawShareLinksParser.parse(withNoFlow).single(),
                ),
                protocolType = RawUpdater.PROTOCOL_VLESS,
            )
            profileDao.insert(existingVisionProfile)
            val noFlowId = profileDao.insert(existingNoFlowProfile)
            val originalProfiles = profileDao.profiles.toList()

            server.enqueue(MockResponse().setBody(withNoFlow))
            server.enqueue(MockResponse().setBody(withVisionFlow.replace("#Vision", "#NoFlow")))

            assertTrue(rawUpdater.refresh(g).isFailure)
            assertEquals(originalProfiles, profileDao.profiles)
            assertEquals(2, server.requestCount)
            assertEquals(null, server.takeRequest().getHeader("Cache-Control"))
            assertEquals("no-cache", server.takeRequest().getHeader("Cache-Control"))

            server.enqueue(MockResponse().setBody(withNoFlow))
            server.enqueue(MockResponse().setBody(withNoFlow))

            assertEquals(1, rawUpdater.refresh(g).getOrThrow())
            assertEquals(4, server.requestCount)
            assertEquals(null, server.takeRequest().getHeader("Cache-Control"))
            assertEquals("no-cache", server.takeRequest().getHeader("Cache-Control"))
            assertEquals(1, profileDao.profiles.size)
            val keptProfile = profileDao.profiles.single()
            assertEquals("NoFlow", keptProfile.name)
            assertEquals(noFlowId, keptProfile.id)
        }

    @Test
    fun `should preserve duplicate Trojan ids by password when provider reorders rows`() = runBlocking {
        server.enqueue(MockResponse().setBody("$trojan1\n$trojan2"))
        val g = group()

        rawUpdater.refresh(g)
        val firstByName = profileDao.profiles.associateBy { it.name }
        val firstId = firstByName.getValue("Trojan1").id
        val secondId = firstByName.getValue("Trojan2").id

        server.enqueue(MockResponse().setBody("$trojan2\n$trojan1"))
        rawUpdater.refresh(g)
        val secondByName = profileDao.profiles.associateBy { it.name }

        assertEquals(firstId, secondByName.getValue("Trojan1").id)
        assertEquals(secondId, secondByName.getValue("Trojan2").id)
    }

    @Test
    fun `should preserve duplicate Shadowsocks ids by method and password when provider reorders rows`() = runBlocking {
        server.enqueue(MockResponse().setBody("$shadowsocks1\n$shadowsocks2"))
        val g = group()

        rawUpdater.refresh(g)
        val firstByName = profileDao.profiles.associateBy { it.name }
        val firstId = firstByName.getValue("SS1").id
        val secondId = firstByName.getValue("SS2").id

        server.enqueue(MockResponse().setBody("$shadowsocks2\n$shadowsocks1"))
        rawUpdater.refresh(g)
        val secondByName = profileDao.profiles.associateBy { it.name }

        assertEquals(firstId, secondByName.getValue("SS1").id)
        assertEquals(secondId, secondByName.getValue("SS2").id)
    }
}
