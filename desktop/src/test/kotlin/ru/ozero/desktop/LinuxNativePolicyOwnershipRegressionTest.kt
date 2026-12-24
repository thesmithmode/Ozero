package ru.ozero.desktop

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

@EnabledOnOs(OS.LINUX)
internal class LinuxNativePolicyOwnershipRegressionTest : MainOrchestrationFixture() {
    @Test
    fun `grouped WARP factory transfers only the admitted generation and original group`() {
        val events = mutableListOf<String>()
        val slot = localWarpSlot("offline")
        val group = UUID.randomUUID().toString()
        val connection = DesktopWarpConnection(egressStartupOutcomeProvider = { _, consent ->
            assertFalse(consent)
            events += "start"
            started { events += "close" }
        })
        DesktopAppTestFixture(home, warpConnection = connection).use { fixture ->
            val factory = fixture.contentState().configuredLinuxNativeFactories(
                setOf("warp"), false, false, slot, group,
            ).single()
            factory.cleanupAfterFailedStart?.close()
            assertTrue(events.isEmpty())
            factory.create().use { target ->
                assertEquals("warp", target.engineId)
                assertEquals(group, target.policyGroupId)
                assertEquals("ozero-test", target.interfaceName)
                assertEquals(listOf("198.51.100.11"), target.upstreamHosts)
                assertTrue(target.isBridge)
                assertFalse(target.isExited())
            }
            factory.cleanupAfterFailedStart?.close()
            assertEquals(listOf("start", "close"), events)
            assertFalse(connection.snapshot().sessionPresent)
        }
    }

    @Test
    fun `rejected WARP factory does not retire a previously admitted egress`() {
        val slot = localWarpSlot("offline")
        var closed = 0
        var starts = 0
        val connection = DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ ->
            starts++
            started { closed++ }
        })
        DesktopAppTestFixture(home, warpConnection = connection).use { fixture ->
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(slot.profile, slot.name, ipv6Enabled = false)
                    .get(5, TimeUnit.SECONDS),
            )
            val prior = connection.egressTarget()
            val rejected = fixture.contentState().configuredLinuxNativeFactories(
                setOf("warp"), false, false, slot,
            ).single()
            assertThrows(IllegalStateException::class.java) { rejected.create() }
            checkNotNull(rejected.cleanupAfterFailedStart).close()
            assertSame(prior, connection.egressTarget())
            assertEquals(1, starts)
            assertEquals(0, closed)
            connection.closeEgressSession()
            assertEquals(1, closed)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed WARP factory retains only a pending native cleanup lease`(retained: Boolean) {
        val slot = localWarpSlot("offline")
        val failure = IOException("native start failed")
        var closes = 0
        val connection = DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Failed(
                failure,
                if (retained) AutoCloseable { closes++ } else null,
            )
        })
        DesktopAppTestFixture(home, warpConnection = connection).use { fixture ->
            val factory = fixture.contentState().configuredLinuxNativeFactories(
                setOf("warp"), false, true, slot,
            ).single()
            val thrown = assertThrows(IllegalStateException::class.java) { factory.create() }
            assertSame(failure, thrown.cause)
            assertEquals(retained, connection.snapshot().sessionPresent)
            checkNotNull(factory.cleanupAfterFailedStart).close()
            assertFalse(connection.snapshot().sessionPresent)
            checkNotNull(factory.cleanupAfterFailedStart).close()
            assertEquals(if (retained) 1 else 0, closes)
        }
    }

    @Test
    fun `unsupported required engine and missing native inputs allocate nothing`() {
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ -> error("Unexpected native start") },
        )
        DesktopAppTestFixture(home, warpConnection = connection).use { fixture ->
            val state = fixture.contentState()
            assertTrue(state.configuredLinuxNativeFactories(setOf("opera"), false, false, null).isEmpty())
            assertThrows(IllegalStateException::class.java) {
                state.configuredLinuxNativeFactories(setOf("warp"), false, false, null)
            }
            assertThrows(IllegalStateException::class.java) {
                state.configuredLinuxNativeFactories(setOf("fptn"), true, false, null)
            }
            assertFalse(connection.snapshot().sessionPresent)
        }
    }

    private fun started(close: () -> Unit) = DesktopWarpConnection.StartupOutcome.Started(
        session = AutoCloseable(close),
        interfaceName = "ozero-test",
        upstreamHosts = listOf("198.51.100.11"),
        peerHandshakeConfirmed = true,
    )
}

internal class NativePolicyAwaitRegressionTest {
    @Test
    fun `interrupted native admission observes late retained owner before reporting cancellation`() {
        val future = CompletableFuture<String>()
        val events = mutableListOf<String>()
        val owner = NativeAttemptOwner { events += "close" }
        Thread.currentThread().interrupt()
        try {
            val thrown = assertThrows(CancellationException::class.java) {
                awaitNativeStart(
                    future,
                    cancel = {
                        events += "cancel"
                        future.complete("retained")
                        throw IOException("cancel transport failed")
                    },
                    observe = {
                        assertEquals("retained", it)
                        events += "observe"
                        owner.claim()
                    },
                )
            }
            assertEquals("cancel transport failed", thrown.suppressed.single().message)
            assertEquals(listOf("cancel", "observe"), events)
        } finally {
            Thread.interrupted()
            owner.close()
        }
        assertEquals(listOf("cancel", "observe", "close"), events)
    }

    @Test
    fun `failed future propagates original native cause without falsely claiming success`() {
        val failure = IOException("native failure")
        val future = CompletableFuture.failedFuture<String>(failure)
        assertSame(
            failure,
            assertThrows(IOException::class.java) {
                awaitNativeStart(future, { error("Unexpected cancellation") }) { error("Unexpected ownership") }
            },
        )
    }

    @Test
    fun `owner retries exact failed cleanup but never cleans an unclaimed admission`() {
        val error = IOException("retry cleanup")
        var closes = 0
        val owner = NativeAttemptOwner {
            closes++
            if (closes == 1) throw error
        }
        owner.close()
        assertEquals(0, closes)
        owner.claim()
        assertSame(error, assertThrows(IOException::class.java) { owner.close() })
        owner.close()
        owner.close()
        assertEquals(2, closes)
    }
}
