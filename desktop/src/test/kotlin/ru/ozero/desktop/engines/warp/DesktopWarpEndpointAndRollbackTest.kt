package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupAttemptResult
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.State
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Isolated
class DesktopWarpEndpointAndRollbackTest {
    private fun parse(
        address: String = "10.64.0.2/32",
        endpoint: String = "192.0.2.1:2408",
    ) = DesktopWarpProfile.parse(
        """
        [Interface]
        PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        Address = $address
        DNS = 1.1.1.1

        [Peer]
        PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        AllowedIPs = 0.0.0.0/0, ::/0
        Endpoint = $endpoint
        """.trimIndent(),
    )

    private fun profile(address: String = "10.64.0.2/32"): DesktopWarpProfile {
        val result = parse(address)
        check(result is DesktopWarpProfileResult.Parsed)
        return result.profile
    }

    @Test
    fun `unsupported preshared key or multiple peers are not silently dropped`() {
        val original = (parse() as DesktopWarpProfileResult.Parsed).profile.render()
        val withPresharedKey = original + "\nPrEsHaReDkEy = secret-value"
        val multiplePeers = original + "\n[Peer]\nPublicKey = other-key\nEndpoint = 192.0.2.2:2408"
        assertEquals(DesktopWarpProfileResult.UnsupportedPeerConfiguration, DesktopWarpProfile.parse(withPresharedKey))
        assertEquals(DesktopWarpProfileResult.UnsupportedPeerConfiguration, DesktopWarpProfile.parse(multiplePeers))
        assertTrue(DesktopWarpProfile.parse(original + "\n# PresharedKey = comment") is DesktopWarpProfileResult.Parsed)
    }

    @Test
    fun `invalid IPv4 or IPv6 interface entries reject the entire profile before startup`() {
        val invalid = listOf(
            "", ",", "10.64.0.1/33", "10.260.1.2/32", "10.0.0.1/-1", "10.0.0.1/a",
            "fd01::2/129", "fd01::gg/128", "10.64.0.1/32, fd01::1%4/128", "10.400.0.1/32, fd01::2/128",
        )
        invalid.forEach { assertEquals(DesktopWarpProfileResult.InvalidProfile, parse(address = it), it) }
    }

    @Test
    fun `bracketed IPv6 and canonical peer host boundaries survive a runtime round trip`() {
        val longest = List(3) { "a".repeat(63) }.plus("b".repeat(61)).joinToString(".")
        val endpoints = listOf(
            "[2001:db8::1]:1", "[fd00::2]:65535", "192.0.2.2:1", "a:65535", "a-b.example.:2408", "$longest:443",
        )
        endpoints.forEach { endpoint ->
            val parsed = parse(endpoint = endpoint)
            check(parsed is DesktopWarpProfileResult.Parsed) { endpoint }
            val roundTrip = DesktopWarpProfile.parse(parsed.profile.runtimeConfig())
            check(roundTrip is DesktopWarpProfileResult.Parsed)
            assertEquals(endpoint, roundTrip.profile.config.peerEndpoint)
        }
    }

    @Test
    fun `invalid peer tokens cannot become service commands or bypass routes`() {
        val longest = List(3) { "a".repeat(63) }.plus("b".repeat(62)).joinToString(".")
        val invalid = listOf(
            "", ":", ":443", "host", "host:0", "host:-1", "host:65536", "host:99999999999999", "host:x",
            "host:44 3", "a\tb:443", "a\u0001b:443", "a..b:443", "x_.example:443", "-x:443", "x-:443",
            "a".repeat(64) + ":443", "$longest:443", "192.0.2.999:80", "1.2.3:80", "2001:db8::1:443",
            "[::1]", "[::1]x443", "[]:443", "[::1:443", "[192.0.2.1]:443", "[fe80::2%10]:443",
            "[2001:db8::2]:", "[::1]:65536", "[::1]:443:80",
        )
        invalid.forEach { assertEquals(DesktopWarpProfileResult.InvalidProfile, parse(endpoint = it), it) }
    }

    @Test
    fun `a publication error and failed rollback retain the only owner until explicit recovery`() {
        val attempts = AtomicInteger()
        val lease = AutoCloseable {
            if (attempts.incrementAndGet() == 1) throw IOException("temporary cleanup failure")
        }
        DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ ->
            StartupOutcome.Started(session = lease, interfaceName = "ozeroRetry", upstreamHosts = emptyList())
        }).use { connection ->
            val result = connection.connectEgressOnly(profile(), "primary").get(5, TimeUnit.SECONDS)
            assertEquals(StartupAttemptResult.FailedCleanupLeasePending, result)
            connection.clearRecoverableFailure()
            val failed = connection.snapshot()
            assertEquals(State.FAILED, failed.state)
            assertTrue(failed.sessionPresent)
            assertTrue(failed.diagnosticFailure is IllegalArgumentException)
            assertEquals("primary", failed.activeProfileName)
            assertNull(connection.egressTarget())
            assertFalse(connection.markVerified())
            assertEquals(StartupAttemptResult.NotStarted, connection.connect(profile(), "blocked").get())
            connection.closeEgressSession()
            assertEquals(2, attempts.get())
            assertEquals(State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().sessionPresent)
            assertNull(connection.snapshot().activeProfileName)
        }
        assertEquals(2, attempts.get())
    }

    @Test
    fun `a cancelled failed start closes only pending ownership and retains failed cleanup for retry`() {
        listOf("absent", "clean", "retry").forEach { mode ->
            val cleanup = AtomicInteger()
            val failure = IOException("retry cleanup")
            val pending = AutoCloseable {
                if (cleanup.incrementAndGet() == 1 && mode == "retry") throw failure
            }
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                StartupOutcome.Failed(IOException("startup failure"), pending.takeUnless { mode == "absent" })
            }).use { connection ->
                val result = connection.connect(profile(), "cancel")
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    assertTrue(connection.cancelConnect())
                } finally {
                    resume.countDown()
                }
                if (mode == "retry") {
                    assertEquals(StartupAttemptResult.FailedCleanupLeasePending, result.get(5, TimeUnit.SECONDS))
                    assertSame(failure, connection.snapshot().diagnosticFailure)
                    assertTrue(connection.snapshot().sessionPresent)
                    connection.closeEgressSession()
                    assertEquals(2, cleanup.get())
                } else {
                    assertEquals(StartupAttemptResult.Cancelled, result.get(5, TimeUnit.SECONDS))
                    assertEquals(if (mode == "absent") 0 else 1, cleanup.get())
                }
                assertEquals(State.STOPPED, connection.snapshot().state)
                assertFalse(connection.snapshot().operationPending)
                assertFalse(connection.snapshot().sessionPresent)
                assertFalse(connection.cancelConnect())
            }
        }
    }

    @Test
    fun `single family egress reopens with only the new addresses and handshake state`() {
        val closed = mutableListOf<String>()
        DesktopWarpConnection(egressStartupOutcomeProvider = { profile, consent ->
            val addresses = profile.config
            val local = addresses.interfaceAddressV4.ifEmpty { addresses.interfaceAddressV6 }
            StartupOutcome.Started(
                session = AutoCloseable { closed += local },
                interfaceName = "ozeroTest",
                upstreamHosts = listOf("192.0.2.1"),
                peerHandshakeConfirmed = consent,
            )
        }).use { connection ->
            val inputs = listOf("10.64.0.2/32", "fd00::2/128")
            inputs.forEachIndexed { index, address ->
                val consent = index == 0
                val result = connection.connectEgressOnly(profile(address), "attempt $index", consent)
                assertEquals(StartupAttemptResult.Active, result.get(5, TimeUnit.SECONDS))
                val target = requireNotNull(connection.egressTarget())
                assertEquals(listOf(address), target.addresses)
                assertEquals(consent, target.peerHandshakeConfirmed)
                assertEquals(consent, connection.snapshot().peerHandshakeConfirmed)
                connection.closeEgressSession()
                assertNull(connection.egressTarget())
                assertFalse(connection.snapshot().peerHandshakeConfirmed)
            }
            assertEquals(inputs, closed)
        }
    }

    @Test
    fun `egress publication advertises only families with a complete peer route`() {
        val dual = profile("10.64.0.2/32, fd00::2/128")
        val cases = listOf(
            Triple(listOf("0.0.0.0/0"), true, listOf("10.64.0.2/32")),
            Triple(listOf("::/0"), true, listOf("fd00::2/128")),
            Triple(listOf("0.0.0.0/0", "::/0"), false, listOf("10.64.0.2/32")),
        )
        DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ ->
            StartupOutcome.Started(
                session = AutoCloseable {},
                interfaceName = "ozeroTest",
                upstreamHosts = listOf("192.0.2.1"),
            )
        }).use { connection ->
            for ((routes, ipv6Enabled, expected) in cases) {
                val candidate = dual.withConfig(dual.config.copy(allowedIps = routes))
                val result = connection.connectEgressOnly(candidate, "test", ipv6Enabled = ipv6Enabled)
                assertEquals(StartupAttemptResult.Active, result.get(5, TimeUnit.SECONDS))
                assertEquals(expected, connection.egressTarget()?.addresses)
                connection.closeEgressSession()
            }
        }
    }
}
