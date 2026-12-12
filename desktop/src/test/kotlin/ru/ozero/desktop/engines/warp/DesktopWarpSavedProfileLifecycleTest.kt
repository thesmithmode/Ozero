package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupAttemptResult
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.resolveDesktopWarpProfile

class DesktopWarpSavedProfileLifecycleTest {
    @Test
    fun `an invalid additional peer route cannot be saved as the first working profile`() = runTest {
        assertRejectedBeforeSave("0.0.0.0/0, 192.0.2.0/33")
    }

    @Test
    fun `a full IPv6 route alone cannot serve an IPv4 only interface`() = runTest {
        assertRejectedBeforeSave("::/0")
    }

    private suspend fun assertRejectedBeforeSave(routes: String) {
        val saved = mutableListOf<DesktopWarpProfileSlot>()
        val first = firstConnect { fixture(routes) }
        val failure = runCatching {
            first.resolve(
                selectedProfile = { null },
                saveProfile = { DesktopWarpProfileSlot(name = "First", profile = it).also(saved::add) },
            )
        }.exceptionOrNull()
        assertTrue(saved.isEmpty())
        assertTrue(failure is IOException)
    }

    @Test
    fun `saved profile switch after premature helper exit retains the new settings and lease owner`(
        @TempDir directory: Path,
    ) = runTest {
        val store = DesktopWarpProfileStore(directory.resolve("profiles.json"))
        var registrations = 0
        val first = firstConnect {
            registrations++
            fixture("0.0.0.0/0")
        }
        val original = first.resolve(
            selectedProfile = { null },
            saveProfile = { profile ->
                DesktopWarpProfileSlot(name = "Initial", profile = profile).also { store.save(listOf(it)) }
            },
        )
        val next = DesktopWarpProfileSlot(
            name = "Second",
            profile = original.profile.withConfig(
                original.profile.config.copy(mtu = 1360, dnsServers = listOf("192.0.2.2")),
            ),
        )
        store.save(listOf(original, next))
        val selected = first.resolve(
            selectedProfile = { resolveDesktopWarpProfile(store.load(), next.id) },
            saveProfile = { error("Unexpected replacement") },
        )
        assertEquals(1, registrations)
        assertEquals(next.id, selected.id)
        assertEquals(listOf("192.0.2.2"), selected.profile.config.dnsServers)
        val exitFailure = IOException("Provider lost before publication")
        val closed = mutableListOf<String>()
        DesktopWarpConnection().use { connection ->
            connection.egressStartupOutcomeProvider = { profile, consent ->
                val name = if (consent && profile.config.mtu == 1360) "Second" else "Initial"
                StartupOutcome.Started(
                    session = AutoCloseable { closed += name },
                    interfaceName = "ozero-test",
                    upstreamHosts = listOf("192.0.2.1"),
                    onExit = if (consent) CompletableFuture() else CompletableFuture.failedFuture(exitFailure),
                )
            }
            val attempt = connection.connectEgressOnly(original.profile, original.name).get(3, TimeUnit.SECONDS)
            assertEquals(StartupAttemptResult.FailedCleanupLeasePending, attempt)
            assertSame(exitFailure, connection.snapshot().diagnosticFailure)
            assertFalse(connection.markVerified())
            assertNull(connection.egressTarget())
            assertEquals(
                StartupAttemptResult.NotStarted,
                connection.connectEgressOnly(selected.profile, selected.name).get(3, TimeUnit.SECONDS),
            )
            connection.closeEgressSession()
            assertEquals(listOf("Initial"), closed)
            assertEquals(
                StartupAttemptResult.Active,
                connection.connectEgressOnly(selected.profile, selected.name, consentHandover = true)
                    .get(3, TimeUnit.SECONDS),
            )
            assertEquals(1360, connection.egressTarget()?.mtu)
            assertEquals(selected.name, connection.snapshot().activeProfileName)
            assertTrue(connection.markVerified())
            connection.closeEgressSession()
            assertEquals(listOf("Initial", "Second"), closed)
        }
    }

    @Test
    fun `cancelled profile switch releases the pending lease and leaves the stored selection reusable`(
        @TempDir directory: Path,
    ) = runTest {
        val store = DesktopWarpProfileStore(directory.resolve("profiles.json"))
        val first = firstConnect { fixture("0.0.0.0/0") }
        val slot = first.resolve(
            selectedProfile = { null },
            saveProfile = { profile ->
                DesktopWarpProfileSlot(name = "Stored", profile = profile).also { store.save(listOf(it)) }
            },
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var closes = 0
        DesktopWarpConnection().use { connection ->
            connection.egressStartupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                StartupOutcome.Started(
                    session = AutoCloseable { closes++ },
                    interfaceName = "ozero-test",
                    upstreamHosts = listOf("192.0.2.1"),
                )
            }
            val attempt = connection.connectEgressOnly(slot.profile, slot.name)
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertTrue(connection.cancelConnect())
            } finally {
                release.countDown()
            }
            assertEquals(StartupAttemptResult.Cancelled, attempt.get(3, TimeUnit.SECONDS))
            assertEquals(1, closes)
            assertNull(connection.snapshot().activeProfileName)
            assertNull(connection.egressTarget())
            val retry = first.resolve(
                selectedProfile = { resolveDesktopWarpProfile(store.load(), slot.id) },
                saveProfile = { error("Unexpected registration") },
            )
            assertEquals(slot.id, retry.id)
            assertEquals(
                StartupAttemptResult.Active,
                connection.connectEgressOnly(retry.profile, retry.name).get(3, TimeUnit.SECONDS),
            )
            connection.closeEgressSession()
            assertEquals(2, closes)
        }
    }

    private fun firstConnect(response: () -> String) = DesktopWarpFirstConnect(
        DesktopWarpAutoConfig(
            transport = object : DesktopWarpRegistrationTransport {
                override suspend fun postJson(url: String, body: String, userAgent: String): Result<String> =
                    Result.success(response())
            },
            mirrors = listOf("https://mirror.example/api/warp"),
        ),
    )

    private fun fixture(routes: String) = """
        [Interface]
        PrivateKey = ${Base64.getEncoder().encodeToString(ByteArray(32) { 3 })}
        Address = 172.16.0.2
        DNS = 192.0.2.1
        MTU = 1280

        [Peer]
        PublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}
        AllowedIPs = $routes
        Endpoint = engage.cloudflareclient.com:4500
    """.trimIndent()
}
