package ru.ozero.desktop

import java.lang.reflect.InvocationTargetException
import java.net.ProtocolException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.CommandResult
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies

class InstalledPackageSmokeDiagnosticsTest {
    @Test
    fun `first helper failure retains only bounded remote frames and redacts sensitive assignments`() {
        val capture = DiagnosticCapture()
        val failure = IllegalStateException("token=synthetic-value")
        failure.stackTrace = buildList {
            add(StackTraceElement("local.client", "localOnly", "local.kt", 11))
            add(StackTraceElement("ozero.helper", "open", null, 20))
            repeat(13) { add(StackTraceElement("ozero.helper", "frame$it", "helper", it + 30)) }
        }.toTypedArray()
        capture.record("Unrelated operation", failure)
        assertNull(capture.detail())
        capture.record(HELPER_FAILURE, failure)
        assertTrue(capture.await())
        val first = requireNotNull(capture.detail())
        assertTrue("token=<redacted>" in first)
        assertFalse("synthetic-value" in first)
        assertFalse("localOnly" in first)
        assertTrue("open(unknown:20)" in first)
        assertTrue("frame10(helper:40)" in first)
        assertFalse("frame11(" in first)
        capture.record(HELPER_FAILURE, IllegalStateException("later diagnostic"))
        assertEquals(first, capture.detail())
    }

    @Test
    fun `missing helper message uses throwable name and empty stack`() {
        val capture = DiagnosticCapture()
        capture.record(HELPER_FAILURE, IllegalArgumentException().apply { stackTrace = emptyArray() })
        assertTrue(capture.await())
        assertEquals("IllegalArgumentException", capture.detail())
    }

    @Test
    fun `policy inspection selects the destination family and matches the entire interface name`() {
        val dependencies = RouteInspection()
        val requireRoute = InstalledLinuxPolicyTunSmoke::class.java.getDeclaredMethod(
            "requireRoute",
            RunDependencies::class.java,
            String::class.java,
            String::class.java,
        ).apply { isAccessible = true }
        for ((family, destination) in listOf("-4" to "203.0.113.7", "-6" to "2001:db8::7")) {
            val command = listOf(family, "route", "get", destination)
            dependencies.response = CommandResult(0, "$destination via gateway\n  dev\tlab0  metric 5")
            requireRoute.invoke(InstalledLinuxPolicyTunSmoke, dependencies, destination, "lab0")
            assertEquals(command, dependencies.commands.last())
            for (output in listOf("", "dev", "lab0 dev other", "dev lab01", "nodev lab0", "dev other lab0")) {
                dependencies.response = CommandResult(0, output)
                val failure = assertThrows(InvocationTargetException::class.java) {
                    requireRoute.invoke(InstalledLinuxPolicyTunSmoke, dependencies, destination, "lab0")
                }
                assertEquals("$destination is not routed through lab0", failure.cause?.message)
            }
            dependencies.response = CommandResult(2, "dev lab0")
            val failure = assertThrows(InvocationTargetException::class.java) {
                requireRoute.invoke(InstalledLinuxPolicyTunSmoke, dependencies, destination, "lab0")
            }
            assertEquals("Policy lab inspection failed: ${command.joinToString(" ")}", failure.cause?.message)
            assertTrue(dependencies.commands.takeLast(8).all { it == command })
        }
        assertEquals(16, dependencies.commands.size)
    }

    @Test
    fun `ineligible policy hosts stop before inspecting routes or opening a session`() {
        val dependencies = RouteInspection()
        for ((os, available) in listOf("Other" to true, "Linux" to false, "linux" to false)) {
            dependencies.osName = os
            dependencies.helperAvailable = available
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.requireIsolatedLab(dependencies)
            }
        }
        assertTrue(dependencies.commands.isEmpty())
    }

    @Test
    fun `complete DNS responses distinguish FakeIP boundaries from ordinary IPv4 addresses`() {
        fun answer(first: Int, second: Int, last: Int): ByteArray =
            InstalledDnsProbe.response.drop(2).toByteArray().apply {
                this[2] = 0x85.toByte()
                this[lastIndex - 3] = first.toByte()
                this[lastIndex - 2] = second.toByte()
                this[lastIndex - 1] = last.toByte()
                this[lastIndex] = last.toByte()
            }

        assertEquals("198.18.0.0", InstalledLinuxPolicyTunSmoke.parseFakeIp(answer(198, 18, 0)))
        assertEquals("198.19.255.255", InstalledLinuxPolicyTunSmoke.parseFakeIp(answer(198, 19, 255)))
        for ((first, second) in listOf(197 to 18, 198 to 17, 198 to 20, 199 to 19, 203 to 0)) {
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.parseFakeIp(answer(first, second, 1))
            }
            assertEquals("DNS bypassed policy FakeIP", failure.message)
        }
    }

    @Test
    fun `partial marker responses retain the protocol error after peer shutdown`() {
        val incomplete = ProtocolException("truncated marker")
        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxPolicyTunSmoke.requireUnavailable { throw incomplete }
        }
        assertSame(incomplete, failure.cause)
        assertEquals("Received an incomplete response after upstream shutdown", failure.message)
    }

    @Test
    fun `UI smoke result paths require a directory and restrict the marker names`() {
        val path = Class.forName("ru.ozero.desktop.DesktopByeDpiPackageUiSmokeKt")
            .getDeclaredMethod("uiSmokeResultPath", String::class.java)
            .apply { isAccessible = true }
        val directory = System.getenv("OZERO_BYEDPI_UI_SMOKE_RESULT_DIR")
        for (marker in listOf("rendered", "compose-failed", "other", "../rendered", "")) {
            if (directory == null) {
                val failure = assertThrows(InvocationTargetException::class.java) { path.invoke(null, marker) }
                assertEquals("The ByeDPI package UI smoke result directory is unavailable.", failure.cause?.message)
            } else if (marker == "rendered" || marker == "compose-failed") {
                assertEquals(Path.of(directory).resolve(marker), path.invoke(null, marker))
            } else {
                val failure = assertThrows(InvocationTargetException::class.java) { path.invoke(null, marker) }
                assertTrue(failure.cause is IllegalArgumentException)
            }
        }
    }

    private class DiagnosticCapture {
        private val type = InstalledLinuxVpnLifecycleSmoke::class.java.declaredClasses
            .single { it.simpleName == "InstalledHelperDiagnosticCapture" }
        private val instance = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

        fun record(message: String, failure: Throwable) {
            type.getDeclaredMethod("record", String::class.java, Throwable::class.java)
                .apply { isAccessible = true }.invoke(instance, message, failure)
        }

        fun detail(): String? {
            val detail = type.getDeclaredField("firstDetail").apply { isAccessible = true }.get(instance)
            return (detail as AtomicReference<*>).get() as String?
        }

        fun await(): Boolean = type.getDeclaredMethod("await").apply { isAccessible = true }.invoke(instance) as Boolean
    }

    private class RouteInspection : RunDependencies {
        override var osName = "Linux"
        override var helperAvailable = false
        var response = CommandResult(1, "")
        val commands = mutableListOf<List<String>>()

        override fun ip(vararg arguments: String): CommandResult {
            commands += arguments.toList()
            return response
        }

        override fun pkexecAuthorizationAvailable(): Boolean = error("Unexpected authorization probe")
        override fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean): Nothing =
            error("Unexpected session")
    }

    private companion object {
        const val HELPER_FAILURE = "Linux helper reported a failed operation"
    }
}
