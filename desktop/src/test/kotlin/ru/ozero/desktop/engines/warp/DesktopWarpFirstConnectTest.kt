package ru.ozero.desktop.engines.warp

import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopWarpProfileSlot

class DesktopWarpFirstConnectTest {
    private val validConf = """
        [Interface]
        PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
        Address = 172.16.0.2
        DNS = 1.1.1.1

        [Peer]
        PublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}
        AllowedIPs = 0.0.0.0/0
        Endpoint = engage.cloudflareclient.com:4500
    """.trimIndent()

    @Test
    fun `first connect and generate exhaust ordinary mirrors without using the dedicated generator`() = runTest {
        val mirrors = DesktopWarpAutoConfig.DEFAULT_MIRRORS
        val calls = mutableListOf<String>()
        val transport = DesktopWarpRegistrationTransport { url, _, _ ->
            calls += url
            if (url == mirrors.last()) Result.success(validConf) else Result.failure(IOException("unavailable"))
        }
        val registration = DesktopWarpAutoConfig(transport, concurrency = 1)
        val saved = mutableListOf<DesktopWarpProfileSlot>()
        val save: suspend (DesktopWarpProfile) -> DesktopWarpProfileSlot = {
            DesktopWarpProfileSlot(name = "Ozero-1", profile = it).also(saved::add)
        }
        DesktopWarpFirstConnect(registration).resolve(selectedProfile = { null }, saveProfile = save)
        DesktopWarpFirstConnect(DesktopWarpAutoConfig(transport, concurrency = 1)).register(save)

        assertEquals(2, saved.size)
        assertEquals(mirrors + mirrors, calls)
        assertFalse(calls.any { it.contains("warp-gen.cyb-portal.org", ignoreCase = true) })
    }

    @Test
    fun `a caller cannot replace a validated mirror with the public generator`() = runTest {
        val ordinary = "https://mirror.example/api/warp"
        val mirrors = mutableListOf(ordinary)
        val transport = FakeTransport(Result.success(validConf))
        val registration = DesktopWarpAutoConfig(transport, mirrors)
        mirrors[0] = DesktopWarpAutoConfig.CYBERPORTAL_API_URL
        registration.register().getOrThrow()
        assertEquals(listOf(ordinary), transport.calls)
    }

    @Test
    fun `missing selected profile registers once then saves validated profile`() = runTest {
        val transport = FakeTransport(Result.success(validConf))
        val saved = mutableListOf<DesktopWarpProfileSlot>()
        val firstConnect = DesktopWarpFirstConnect(auto(transport))

        val profile = firstConnect.resolve(
            selectedProfile = { null },
            saveProfile = { config ->
                DesktopWarpProfileSlot(name = "Ozero-1", profile = config).also(saved::add)
            },
        )

        assertEquals(1, transport.calls.size)
        assertEquals(listOf(profile), saved)
        assertEquals("engage.cloudflareclient.com:4500", profile.profile.config.peerEndpoint)
    }

    @Test
    fun `selected profile skips registration`() = runTest {
        val transport = FakeTransport(Result.success(validConf))
        val existing = DesktopWarpProfileSlot(
            name = "Imported",
            profile = (DesktopWarpProfile.parse(validConf) as DesktopWarpProfileResult.Parsed).profile,
        )
        val firstConnect = DesktopWarpFirstConnect(auto(transport))

        val selected = firstConnect.resolve(
            selectedProfile = { existing },
            saveProfile = { error("Selected profile must not be replaced") },
        )

        assertEquals(existing, selected)
        assertTrue(transport.calls.isEmpty())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `cancellation during registration does not save a profile`() = runTest {
        val transport = FakeTransport(suspended = true)
        val saved = mutableListOf<DesktopWarpProfileSlot>()
        val firstConnect = DesktopWarpFirstConnect(auto(transport))
        val registration = launch {
            firstConnect.resolve(
                selectedProfile = { null },
                saveProfile = { config ->
                    DesktopWarpProfileSlot(name = "Ozero-1", profile = config).also(saved::add)
                },
            )
        }

        runCurrent()
        registration.cancelAndJoin()

        assertTrue(transport.calls.isNotEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `registration failure preserves missing profile`() = runTest {
        val firstConnect = DesktopWarpFirstConnect(auto(FakeTransport(Result.failure(IOException("offline")))))
        var saved = false

        val failure = runCatching {
            firstConnect.resolve(
                selectedProfile = { null },
                saveProfile = { config ->
                    saved = true
                    DesktopWarpProfileSlot(name = "Ozero-1", profile = config)
                },
            )
        }.exceptionOrNull()

        assertEquals("offline", failure?.message)
        assertNotNull(failure)
        assertFalse(saved)
    }

    private fun auto(transport: DesktopWarpRegistrationTransport) = DesktopWarpAutoConfig(
        transport = transport,
        mirrors = listOf("https://test-mirror.example/api/warp"),
        concurrency = 1,
        totalBudgetMs = 2_000,
        perMirrorTimeoutMs = 1_000,
    )

    private class FakeTransport(
        private val result: Result<String>? = null,
        private val suspended: Boolean = false,
    ) : DesktopWarpRegistrationTransport {
        val calls = mutableListOf<String>()

        override suspend fun postJson(url: String, body: String, userAgent: String): Result<String> {
            calls += url
            if (suspended) awaitCancellation()
            return result ?: Result.failure(IOException("no fake response"))
        }
    }
}
