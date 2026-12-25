package ru.ozero.desktop

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.engines.fptn.DesktopFptnEgressTarget
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnRunnerSession
import ru.ozero.desktop.vpn.core.DesktopVpnController

@EnabledOnOs(OS.LINUX)
internal class LinuxFptnPolicyOwnershipRegressionTest : MainOrchestrationFixture() {
    @Test
    fun `grouped FPTN plan is lazy and retains exact supplied owner group alongside WARP`() {
        saveLocalFptnToken()
        val events = CopyOnWriteArrayList<String>()
        val parent = UUID.randomUUID().toString()
        val group = UUID.randomUUID().toString()
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, server, _, _, mode ->
                assertEquals(FptnDesktopConnection.RoutingMode.EGRESS_ONLY, mode)
                assertEquals("node.example", server.host)
                events += "prepare"
                val process = OwnedProcess()
                FptnRunnerSession(
                    process, "".reader().buffered(), process.outputStream,
                    AutoCloseable { events += "routes" },
                    AutoCloseable { events += "tun" },
                    Files.createTempDirectory(home, "bridge"),
                    DesktopFptnEgressTarget(
                        "ozero-fptn", listOf("10.0.0.1/32", "fd00::1/126"), 1420,
                        listOf("192.0.2.3"), parent, CompletableFuture.completedFuture(Unit),
                        CompletableFuture(), process::isAlive, { true },
                    ),
                )
            },
        )
        DesktopAppTestFixture(home, fptnConnection = connection).use { fixture ->
            val factories = fixture.contentState().configuredLinuxNativeFactories(
                setOf("fptn", "warp"), true, false, localWarpSlot("offline"), group,
            )
            assertEquals(listOf("warp", "fptn"), factories.map { it.engineId })
            assertTrue(events.isEmpty())
            val fptn = factories.last()
            fptn.create().use { target ->
                assertEquals(group, target.policyGroupId)
                assertEquals(parent, target.parentHelperLeaseId)
                assertEquals("ozero-fptn", target.interfaceName)
                assertEquals(listOf("192.0.2.3"), target.upstreamHosts)
                assertTrue(target.supportsIpv6)
                assertFalse(target.isExited())
                val owned = connection.activeEgressTarget()
                val replacement = fixture.contentState().configuredLinuxNativeFactories(
                    setOf("fptn"), true, false, null,
                ).single()
                assertThrows(IllegalStateException::class.java) { replacement.create() }
                checkNotNull(replacement.cleanupAfterFailedStart).close()
                assertSame(owned, connection.activeEgressTarget())
                assertEquals(listOf("prepare"), events)
            }
            checkNotNull(fptn.cleanupAfterFailedStart).close()
            assertEquals(listOf("prepare", "routes", "tun"), events)
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        }
    }

    @Test
    fun `failed FPTN startup propagates the native diagnostic without taking an owner`() {
        saveLocalFptnToken()
        val failure = IOException("synthetic native startup failure")
        val connection = FptnDesktopConnection.forTesting(runnerStarter = { _, _, _, _, _ -> throw failure })
        DesktopAppTestFixture(home, fptnConnection = connection).use { fixture ->
            val factory = fixture.contentState().configuredLinuxNativeFactories(
                setOf("fptn"), false, false, null,
            ).single()
            val thrown = assertThrows(IllegalStateException::class.java) { factory.create() }
            assertSame(failure, thrown.cause)
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            checkNotNull(factory.cleanupAfterFailedStart).close()
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertFalse(connection.snapshot().operationPending)
        }
    }

    private class OwnedProcess : Process() {
        private val exit = CompletableFuture<Process>()
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun onExit() = exit
        override fun isAlive() = !exit.isDone
        override fun destroy() {
            exit.complete(this)
        }
        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
        override fun waitFor(): Int {
            destroy()
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            destroy()
            return true
        }
    }
}
