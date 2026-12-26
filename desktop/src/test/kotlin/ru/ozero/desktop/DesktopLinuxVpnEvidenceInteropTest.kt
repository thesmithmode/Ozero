package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringRestoreResult
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

@EnabledOnOs(OS.LINUX)
internal class DesktopLinuxVpnEvidenceInteropTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `real sanitized connection events are attributed to each engine and later failure is visible`() {
        val script = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .map { it.resolve("desktop/scripts/linux_vpn_evidence.py") }
            .first { Files.isRegularFile(it) }
        val log = directory.resolve("desktop.log")
        val store = DesktopLogStore(log)
        val engines = listOf("BYEDPI", "WARP", "FPTN", "URNETWORK", "SINGBOX", "OPERA", "MASQUE", "GFVPN")
        for (engine in engines) {
            val progress = DesktopConnectProgress(engine, store::append, store::appendFailure)
            progress.trace {
                val policy = engine.lowercase()
                progress.evidence.policyEngine(policy)
                progress.evidence.karingReleased(true)
                progress.advance(DesktopConnectPhase.VERIFYING)
                progress.evidence.internetResult(
                    true, policy, true, LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null)),
                )
                progress.evidence.karingRestore(KaringRestoreResult.SKIPPED)
                CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
            }.join()
        }
        val proof = store.readRecent().first { " proof run=" in it }
        val runId = proof.substringAfter("proof run=").substringBefore(' ')
        assertTrue(runId.matches(Regex("[0-9a-f]{12}")))
        val (status, output) = report(script, log, runId)
        assertEquals(0, status)
        for (engine in engines) {
            assertTrue(output.lineSequence().any { it.startsWith("$engine: подтверждено run=$runId attempt=") })
        }
        assertTrue("192.0.2.1" !in output)

        val failed = DesktopConnectProgress("WARP", store::append, store::appendFailure)
        failed.trace {
            failed.advance(DesktopConnectPhase.VERIFYING)
            CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(true, "private"))
        }.join()
        for (selectedRun in listOf(null, runId)) {
            val (failedStatus, failedOutput) = report(script, log, selectedRun)
            assertEquals(1, failedStatus)
            assertTrue(failedOutput.lineSequence().any { it.startsWith("WARP: Karing не подтверждён") })
            assertTrue("private" !in failedOutput)
        }
    }

    private fun report(script: Path, log: Path, runId: String?): Pair<Int, String> {
        val output = directory.resolve("report.txt")
        val command = listOf("/usr/bin/python3", "-I", "-B", script.toString(), "--file", log.toString()) +
            (runId?.let { listOf("--run", it) } ?: emptyList())
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            check(process.waitFor(5, TimeUnit.SECONDS))
            error("Evidence reporter timed out")
        }
        return process.exitValue() to Files.readString(output)
    }
}
