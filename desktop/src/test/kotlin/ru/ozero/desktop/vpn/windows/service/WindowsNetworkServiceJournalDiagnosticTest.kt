package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class WindowsNetworkServiceJournalDiagnosticTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `failure rendering redacts credentials and URI and bounds cause chains`() {
        val journal = WindowsNetworkServiceJournal(temp)
        var failure: Throwable = IllegalStateException("cause-0")
        repeat(5) { index -> failure = IllegalArgumentException("cause-${index + 1}", failure) }
        failure = IllegalArgumentException(
            "cause-5 credential=creds password:pw token=abc https://host/private",
            failure,
        )

        val rendered = journal.invokePrivate("renderFailure", "HEV_NATIVE", failure) as String

        assertTrue(rendered.contains(" HEV_NATIVE\n"))
        assertTrue(rendered.contains("credential=<redacted>"))
        assertTrue(rendered.contains("password=<redacted>"))
        assertTrue(rendered.contains("token=<redacted>"))
        assertTrue(rendered.contains("<uri-redacted>"))
        assertFalse(rendered.contains("creds"))
        assertFalse(rendered.contains("https://host"))
        assertTrue(rendered.contains("cause-5"))
        assertFalse(rendered.contains("cause-0"))
        assertTrue(rendered.lines().count { it.startsWith("java.lang.") } <= 4)
    }

    @Test
    fun `suppressed cleanup failures survive long stacks and cycles with redaction`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val cause = IOException("snapshot failed")
        val failure = IllegalStateException("start failed", cause)
        val cleanup = IOException("rollback token=secret https://example.invalid/private")
        cleanup.initCause(failure)
        failure.addSuppressed(cleanup)
        repeat(12) { index -> failure.addSuppressed(IOException("extra-$index")) }
        failure.stackTrace = Array(200) { StackTraceElement("x".repeat(200), "method", "long.kt", it) }
        journal.recordFailure("PACKET_START", failure)
        val rendered = Files.readString(temp.resolve("service-diagnostics.log"))
        assertTrue(rendered.contains("snapshot failed"))
        assertTrue(rendered.contains("Suppressed: java.io.IOException: rollback token=<redacted> <uri-redacted>"))
        assertFalse(rendered.contains("token=secret"))
        assertFalse(rendered.contains("example.invalid"))
        assertTrue(rendered.length <= 12 * 1024)
        assertTrue(rendered.lines().count { it.startsWith("Suppressed: ") } <= 4)
    }

    @Test
    fun `diagnostic rotation preserves previous file and starts a fresh active log`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val active = temp.resolve("service-diagnostics.log")
        val previous = temp.resolve("service-diagnostics.previous.log")
        val oldContents = "x".repeat(1024 * 1024)
        Files.writeString(active, oldContents)

        journal.invokePrivate("appendDiagnostic", "new failure record\n")

        assertEquals(oldContents, Files.readString(previous))
        assertEquals("new failure record\n", Files.readString(active))
    }

    @Test
    fun `failure journal rate limits repeated category but records another category`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val active = temp.resolve("service-diagnostics.log")

        journal.recordFailure("HEV_NATIVE", IllegalStateException("first detail"))
        journal.recordFailure("HEV_NATIVE", IllegalStateException("suppressed duplicate"))
        journal.recordFailure("DNS_RESTORE", IllegalStateException("different category"))

        val contents = Files.readString(active)
        assertTrue(contents.contains("first detail"))
        assertFalse(contents.contains("suppressed duplicate"))
        assertTrue(contents.contains("different category"))
        assertThrows(IllegalArgumentException::class.java) {
            journal.recordFailure("invalid category", IllegalStateException("detail"))
        }
    }

    @Test
    fun `a failed diagnostic write does not suppress the next failure`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val active = Files.createDirectory(temp.resolve("service-diagnostics.log"))

        assertThrows(IOException::class.java) {
            journal.recordFailure("WARP_START", IllegalStateException("blocked write"))
        }
        Files.delete(active)
        journal.recordFailure("WARP_START", IllegalStateException("route install failure"))

        assertTrue(Files.readString(active).contains("route install failure"))
    }

    private fun Any.invokePrivate(name: String, vararg args: Any): Any? {
        val method = javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }
        method.isAccessible = true
        return try {
            method.invoke(this, *args)
        } catch (failure: java.lang.reflect.InvocationTargetException) {
            throw failure.targetException
        }
    }
}
