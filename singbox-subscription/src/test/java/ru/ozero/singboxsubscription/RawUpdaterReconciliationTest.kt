package ru.ozero.singboxsubscription

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RawUpdaterReconciliationTest : RawUpdaterTestFixture() {
    @Test
    fun `should reject Shadowsocks plugins without replacing a usable snapshot`() = runBlocking {
        val pluginA =
            """
            {
              "outbounds": [
                {
                  "type": "shadowsocks",
                  "tag": "Plugin A",
                  "server": "ss-plugin.example.com",
                  "server_port": 8388,
                  "method": "aes-128-gcm",
                  "password": "same-password",
                  "plugin": "obfs-local",
                  "plugin_opts": "obfs=http"
                },
                {
                  "type": "shadowsocks",
                  "tag": "Plugin B",
                  "server": "ss-plugin.example.com",
                  "server_port": 8388,
                  "method": "aes-128-gcm",
                  "password": "same-password",
                  "plugin": "v2ray-plugin",
                  "plugin_opts": "mode=websocket"
                }
              ]
            }
            """.trimIndent()
        val pluginB =
            """
            {
              "outbounds": [
                {
                  "type": "shadowsocks",
                  "tag": "Plugin B",
                  "server": "ss-plugin.example.com",
                  "server_port": 8388,
                  "method": "aes-128-gcm",
                  "password": "same-password",
                  "plugin": "v2ray-plugin",
                  "plugin_opts": "mode=websocket"
                },
                {
                  "type": "shadowsocks",
                  "tag": "Plugin A",
                  "server": "ss-plugin.example.com",
                  "server_port": 8388,
                  "method": "aes-128-gcm",
                  "password": "same-password",
                  "plugin": "obfs-local",
                  "plugin_opts": "obfs=http"
                }
              ]
            }
            """.trimIndent()
        server.enqueue(MockResponse().setBody(pluginA))
        val g = group()

        val first = rawUpdater.refresh(g)

        server.enqueue(MockResponse().setBody(pluginB))
        val second = rawUpdater.refresh(g)

        assertTrue(first.isFailure)
        assertTrue(second.isFailure)
        assertTrue(profileDao.profiles.isEmpty())
    }

    @Test
    fun `should not match corrupted existing blob to incoming valid profile`() = runBlocking {
        server.enqueue(MockResponse().setBody(vless1))
        val g = group()
        profileDao.profiles.add(
            ru.ozero.singboxroom.entity.ProxyProfile(
                id = 501L,
                groupId = g.id,
                name = "Corrupted",
                beanBlob = byteArrayOf(9, 8, 7),
                protocolType = RawUpdater.PROTOCOL_VLESS,
            ),
        )

        rawUpdater.refresh(g)

        assertEquals(1, profileDao.profiles.size)
        assertTrue(profileDao.profiles.none { it.id == 501L })
        assertEquals("S1", profileDao.profiles.single().name)
    }

    @Test
    fun `should preserve single existing stable id without forcing full identity`() = runBlocking {
        server.enqueue(MockResponse().setBody(vless1))
        val g = group()

        rawUpdater.refresh(g)
        val first = profileDao.profiles.single()

        val renamed =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443?type=tcp&security=none#RenamedAgain"
        server.enqueue(MockResponse().setBody(renamed))
        rawUpdater.refresh(g)

        val refreshed = profileDao.profiles.single()
        assertEquals(first.id, refreshed.id)
        assertEquals("RenamedAgain", refreshed.name)
    }

    @Test
    fun `should preserve cached rows when successful response has null body`() = runBlocking {
        val mockedResponse = mockk<Response>(relaxed = true).apply {
            every { body } returns null
            every { isSuccessful } returns true
            every { header("Subscription-Userinfo") } returns null
            every { code } returns 200
        }
        val mockedCall = mockk<Call>(relaxed = true)
        every { mockedCall.enqueue(any()) } answers {
            (args.first() as Callback).onResponse(mockedCall, mockedResponse)
        }
        val mockedClient = mockk<OkHttpClient>()
        every { mockedClient.newCall(any()) } returns mockedCall
        rawUpdater = RawUpdater(mockedClient, groupDao, profileDao)
        val g = group()
        profileDao.profiles.add(
            ru.ozero.singboxroom.entity.ProxyProfile(
                id = 701L,
                groupId = g.id,
                name = "Stale",
                beanBlob = byteArrayOf(1, 2, 3),
                protocolType = RawUpdater.PROTOCOL_VLESS,
            ),
        )

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertEquals(1, profileDao.profiles.size)
        assertEquals(701L, profileDao.profiles.single().id)
    }

    @Test
    fun `should leave unrelated group rows when refresh removes stale rows`() = runBlocking {
        server.enqueue(MockResponse().setBody(vless1))
        val target = group(id = 10L)
        val other = group(id = 11L)
        profileDao.profiles.add(
            ru.ozero.singboxroom.entity.ProxyProfile(
                id = 801L,
                groupId = target.id,
                name = "Target stale",
                beanBlob = byteArrayOf(8, 0, 1),
                protocolType = RawUpdater.PROTOCOL_VLESS,
            ),
        )
        profileDao.profiles.add(
            ru.ozero.singboxroom.entity.ProxyProfile(
                id = 802L,
                groupId = other.id,
                name = "Other",
                beanBlob = byteArrayOf(8, 0, 2),
                protocolType = RawUpdater.PROTOCOL_VLESS,
            ),
        )

        rawUpdater.refresh(target)

        assertFalse(profileDao.profiles.any { it.id == 801L })
        assertTrue(profileDao.profiles.any { it.id == 802L && it.groupId == other.id })
        assertTrue(profileDao.profiles.any { it.groupId == target.id && it.name == "S1" })
    }

    @Test
    fun `committed refresh retries reconciliation from persisted rows before another download`() = runBlocking {
        val g = group()
        val staleId = 901L
        profileDao.profiles.add(
            ru.ozero.singboxroom.entity.ProxyProfile(
                id = staleId,
                groupId = g.id,
                name = "Removed",
                beanBlob = byteArrayOf(9, 0, 1),
                protocolType = RawUpdater.PROTOCOL_VLESS,
            ),
        )
        var selectedId: Long? = staleId
        var failCleanup = true
        val reconcile: suspend () -> Unit = {
            if (selectedId != null && profileDao.getById(checkNotNull(selectedId)) == null) {
                if (failCleanup) throw IOException("fixture")
                selectedId = null
            }
        }
        rawUpdater = RawUpdater(
            OkHttpClient(), groupDao, profileDao, reconcileCommittedSelections = reconcile,
        )
        server.enqueue(MockResponse().setBody(vless1))

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertTrue(isTransientSubscriptionRefreshFailure(checkNotNull(result.exceptionOrNull())))
        assertEquals(staleId, selectedId)
        assertEquals(null, profileDao.getById(staleId))
        val committed = groupDao.getById(g.id)
        assertEquals(null, committed?.lastRefreshErrorCode)
        assertEquals(1, committed?.lastServerCount)

        rawUpdater = RawUpdater(
            OkHttpClient(), groupDao, profileDao, reconcileCommittedSelections = reconcile,
        )
        assertTrue(rawUpdater.refresh(g).isFailure)
        assertEquals(1, server.requestCount)

        failCleanup = false
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(rawUpdater.refresh(g).isFailure)
        assertEquals(null, selectedId)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `cancelled selection reconciliation after commit preserves successful database state`() = runBlocking {
        val g = group()
        var reconciliations = 0
        rawUpdater = RawUpdater(
            OkHttpClient(),
            groupDao,
            profileDao,
            reconcileCommittedSelections = {
                if (++reconciliations == 2) throw kotlinx.coroutines.CancellationException("fixture")
            },
        )
        server.enqueue(MockResponse().setBody(vless1))

        val failure = runCatching { rawUpdater.refresh(g) }.exceptionOrNull()

        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(1, profileDao.profiles.size)
        assertEquals(null, groupDao.getById(g.id)?.lastRefreshErrorCode)
        assertEquals(1, groupDao.getById(g.id)?.lastServerCount)
    }
}
