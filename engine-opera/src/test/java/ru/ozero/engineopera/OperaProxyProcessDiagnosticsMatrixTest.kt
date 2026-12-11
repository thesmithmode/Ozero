package ru.ozero.engineopera

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OperaProxyProcessDiagnosticsMatrixTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `launcher drains merged output and reports only sanitized diagnostics`() {
        val reported = mutableListOf<String>()
        val latch = CountDownLatch(3)
        val launcher = SubprocessOperaProxyLauncher(
            binary = executable(
                "echo 'CRITICAL All API proxy candidates failed: private detail' >&2\n" +
                    "echo 'CRITICAL Failed to start: private detail'\n" +
                    "echo 'CRITICAL Unable to parse bundled certificate: private detail' >&2\n" +
                    "echo 'CRITICAL unrelated diagnostic'\n" +
                    "exit 7\n",
            ),
            workDir = File(temp, "work"),
            reportNativeOutput = {
                synchronized(reported) { reported += it }
                latch.countDown()
            },
        )

        val process = launcher.launch(OperaProxyConfig(), 18_080)
        try {
            assertTrue(latch.await(3, TimeUnit.SECONDS), "expected recognized diagnostics to be drained")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (process.alive && System.nanoTime() < deadline) Thread.yield()

            assertFalse(process.alive)
            assertEquals(7, process.exitCode)
            assertEquals(
                listOf("api bootstrap failed", "listener startup failed", "bundled CA rejected"),
                synchronized(reported) { reported.toList() },
            )
        } finally {
            process.stop()
        }
    }

    @Test
    fun `diagnostic callback failure does not prevent process cleanup`() {
        val launcher = SubprocessOperaProxyLauncher(
            binary = executable("echo 'CRITICAL Failed to start: detail'\nexit 0\n"),
            workDir = File(temp, "work"),
            reportNativeOutput = { error("logger unavailable") },
        )

        val process = launcher.launch(OperaProxyConfig(), 18_081)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (process.alive && System.nanoTime() < deadline) Thread.yield()
        assertFalse(process.alive)
        assertEquals(0, process.exitCode)
        process.stop()
    }

    private fun executable(body: String): File = File(temp, "opera-${System.nanoTime()}").apply {
        writeText("#!/bin/sh\n$body")
        check(setExecutable(true))
    }

    @Test
    fun `stop escalates when child ignores termination and removes the manual endpoint`() {
        val ready = CountDownLatch(1)
        val launcher = SubprocessOperaProxyLauncher(
            binary = executable("trap '' TERM\necho 'CRITICAL Failed to start: fixture'\nexec sleep 30\n"),
            workDir = File(temp, "work"),
            reportNativeOutput = { ready.countDown() },
        )
        val process = launcher.launch(OperaProxyConfig(serverAddress = "example.com,192.0.2.7:443"), 18082)

        try {
            assertTrue(ready.await(3, TimeUnit.SECONDS))
            assertTrue(process.alive)
        } finally {
            process.stop()
        }

        assertFalse(process.alive)
        assertTrue(temp.listFiles().orEmpty().none { it.extension == "csv" })
    }
}
