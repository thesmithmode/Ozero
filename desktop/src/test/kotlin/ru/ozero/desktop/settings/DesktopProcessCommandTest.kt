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
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/setpriv")))

        val output = tempDirectory.resolve("child-output.txt")
        val processRef = AtomicReference<Process?>()
        val failureRef = AtomicReference<Throwable?>()
        val builder = ProcessBuilder(
            parentBoundCommand(
                listOf("/bin/sh", "-c", "printf '%s' \"\$OZERO_LAUNCHER_TEST_VALUE\"; exec /bin/sleep 30"),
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
}
