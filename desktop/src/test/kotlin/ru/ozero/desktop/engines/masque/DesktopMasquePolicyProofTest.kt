package ru.ozero.desktop.engines.masque

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetProxy
import ru.ozero.desktop.engines.singbox.attachProbe
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopMasquePolicyProofTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a lost or replaced hook revision cannot retain or restore route proof`() {
        val binary = Files.createFile(directory.resolve("usque"))
        if (Files.getFileStore(binary).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(
                binary,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
            )
        }
        val process = ProofProcess()
        lateinit var revisionFile: Path
        val engineRuntime = DesktopMasqueRuntime(
            launch = { _, _, marker ->
                revisionFile = marker.resolveSibling("${marker.fileName}.revision")
                Files.writeString(marker, "ready")
                Files.writeString(revisionFile, "a".repeat(32))
                process
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { true },
        )
        val events = mutableListOf<String>()
        val policy = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        )
        DesktopMasqueAdapter(binary, directory.resolve("private"), engineRuntime).use { adapter ->
            policy.use {
                val config = JSONObject()
                    .put("profileJson", PROFILE)
                    .put("transport", "H2")
                    .put("ipv6Enabled", false)
                    .toString()
                val target = PolicyTunTargetProxy.start(adapter, config, listOf("192.0.2.1"), "masque")
                val started = policy.startTargets(listOf(target), false)
                assertEquals(DesktopProxyConnection.StartOutcome.Started, started.get(5, TimeUnit.SECONDS))
                val session = checkNotNull(policy.currentPolicySession)
                val result = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.2", null, null, null))
                val startup = Job()
                assertTrue(policy.attachProbe(session, startup))
                startup.complete()
                assertTrue(policy.markVerified(session, result))
                assertEquals(DesktopVpnController.State.VERIFIED, policy.snapshot().state)

                Files.delete(revisionFile)
                assertFalse(policy.recheck(session))
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, policy.snapshot().state)
                Files.writeString(revisionFile, "b".repeat(32))
                val retry = Job()
                assertTrue(policy.recheck(session, retry))
                Files.writeString(revisionFile, "c".repeat(32))
                policy.completeRecheck(session, retry, result)
                retry.complete()
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, policy.snapshot().state)

                val latest = Job()
                assertTrue(policy.recheck(session, latest))
                policy.completeRecheck(session, latest, result)
                latest.complete()
                assertEquals(DesktopVpnController.State.VERIFIED, policy.snapshot().state)
                assertFalse(events.contains("routes:close"))
                assertTrue(policy.disconnectSession(session).get(5, TimeUnit.SECONDS))
                assertFalse(Files.exists(revisionFile))
                assertFalse(process.isAlive)
            }
        }
    }

    private class ProofProcess : Process() {
        private val exit = CompletableFuture<Process>()

        @Volatile
        private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitValue()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun isAlive(): Boolean = alive
        override fun onExit(): CompletableFuture<Process> = exit
        override fun destroy() {
            alive = false
            exit.complete(this)
        }
    }

    private companion object {
        const val PROFILE =
            """{"private_key":"private","endpoint_pub_key":"public","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"account-id","access_token":"token"}"""
    }
}
