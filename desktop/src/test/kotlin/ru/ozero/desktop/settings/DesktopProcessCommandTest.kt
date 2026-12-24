package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DesktopProcessCommandTest {
    @TempDir
    lateinit var tempDirectory: Path

    @Test
    fun `Linux child command is bound to the desktop parent lifetime`() {
        if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) return

        assertEquals(
            listOf("/usr/bin/setpriv", "--pdeathsig=TERM", "--", "/usr/libexec/ozero/engine", "run"),
            parentBoundCommand(listOf("/usr/libexec/ozero/engine", "run")),
        )
    }

    @Test
    fun `Linux pdeath child survives launch caller and retains process builder settings`() {
        verifyParentBoundChild(noNewPrivileges = false)
    }

    @Test
    fun `Linux immutable runtime child remains parent bound with no new privileges`() {
        verifyParentBoundChild(noNewPrivileges = true)
    }

    private fun verifyParentBoundChild(noNewPrivileges: Boolean) {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/setpriv")))

        val output = tempDirectory.resolve("child-output.txt")
        val processRef = AtomicReference<Process?>()
        val failureRef = AtomicReference<Throwable?>()
        val builder = ProcessBuilder(
            parentBoundCommand(
                listOf("/bin/sh", "-c", "printf '%s' \"\$OZERO_LAUNCHER_TEST_VALUE\"; exec /bin/sleep 30"),
                noNewPrivileges = noNewPrivileges,
            ),
        ).redirectOutput(output.toFile()).apply {
            environment()["OZERO_LAUNCHER_TEST_VALUE"] = "environment-and-redirection-preserved"
        }
        val launchCaller = Thread {
            try {
                processRef.set(startParentBoundProcess(builder))
            } catch (failure: Throwable) {
                failureRef.set(failure)
            }
        }

        launchCaller.start()
        launchCaller.join(TimeUnit.SECONDS.toMillis(5))

        val process = processRef.get()
        try {
            assertFalse(launchCaller.isAlive, "process launch did not return")
            assertEquals(null, failureRef.get())
            assertNotNull(process)
            assertFalse(
                process!!.waitFor(1_200, TimeUnit.MILLISECONDS),
                "pdeathsig killed the child with its short-lived caller",
            )
            assertEquals("environment-and-redirection-preserved", Files.readString(output))
            if (noNewPrivileges) {
                val status = Files.readAllLines(Path.of("/proc", process.pid().toString(), "status"))
                assertTrue(status.any { it.startsWith("NoNewPrivs:") && it.substringAfter(':').trim() == "1" })
            }
        } finally {
            if (launchCaller.isAlive) {
                launchCaller.interrupt()
                launchCaller.join(TimeUnit.SECONDS.toMillis(5))
            }
            val child = processRef.get() ?: process
            child?.destroy()
            if (child != null && !child.waitFor(500, TimeUnit.MILLISECONDS)) {
                child.destroyForcibly().waitFor(500, TimeUnit.MILLISECONDS)
            }
        }
        assertTrue(process?.isAlive == false, "test child was not stopped")
    }

    @Test
    fun `self-bound auth child requires a stable creator thread without changing its command`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/setpriv")))

        // Like the packaged C agent, this process sets PR_SET_PDEATHSIG itself.
        // The outer command is deliberately not a recognized setpriv wrapper.
        val command = listOf(
            "/bin/sh",
            "-c",
            "exec /usr/bin/setpriv --pdeathsig=TERM -- /bin/sh -c 'echo READY; exec /bin/sleep 30'",
        )
        for (stableCreator in listOf(false, true)) {
            val processRef = AtomicReference<Process?>()
            val failureRef = AtomicReference<Throwable?>()
            val caller = Thread {
                try {
                    val builder = ProcessBuilder(command)
                    val process = if (stableCreator) startSelfParentBoundLinuxProcess(builder) else builder.start()
                    processRef.set(process)
                    // Confirm the child set its death signal before the caller thread exits.
                    check(process.inputStream.bufferedReader().readLine() == "READY")
                } catch (failure: Throwable) {
                    failureRef.set(failure)
                }
            }.apply { isDaemon = true }
            caller.start()
            try {
                caller.join(TimeUnit.SECONDS.toMillis(5))
                assertFalse(caller.isAlive, "test child did not report readiness")
                assertEquals(null, failureRef.get())
                val child: Process? = processRef.get()
                check(child != null) { "The test child did not launch" }
                if (stableCreator) {
                    assertFalse(child.waitFor(1_200, TimeUnit.MILLISECONDS), "self-bound agent died with its caller")
                } else {
                    assertTrue(child.waitFor(5, TimeUnit.SECONDS), "control child did not receive its death signal")
                    assertEquals(143, child.exitValue())
                }
            } finally {
                val child = processRef.get()
                child?.destroy()
                if (child != null && !child.waitFor(500, TimeUnit.MILLISECONDS)) {
                    child.destroyForcibly().waitFor(500, TimeUnit.MILLISECONDS)
                }
                if (caller.isAlive) {
                    caller.interrupt()
                    caller.join(TimeUnit.SECONDS.toMillis(5))
                }
            }
        }
    }
}
