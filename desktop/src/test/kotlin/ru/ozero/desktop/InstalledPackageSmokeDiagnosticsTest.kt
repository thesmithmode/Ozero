package ru.ozero.desktop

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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
        for ((family, destination) in listOf("-4" to "203.0.113.7", "-6" to "2001:db8::7")) {
            val command = listOf(family, "route", "get", destination)
            dependencies.response = CommandResult(0, "$destination via gateway\n  dev\tlab0  metric 5")
            InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, destination, "lab0")
            assertEquals(command, dependencies.commands.last())
            for (output in listOf("", "dev", "lab0 dev other", "dev lab01", "nodev lab0", "dev other lab0")) {
                dependencies.response = CommandResult(0, output)
                val failure = assertThrows(IllegalStateException::class.java) {
                    InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, destination, "lab0")
                }
                assertEquals("$destination is not routed through lab0", failure.message)
            }
            dependencies.response = CommandResult(2, "dev lab0")
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, destination, "lab0")
            }
            assertEquals("Policy lab inspection failed: ${command.joinToString(" ")}", failure.message)
            assertTrue(dependencies.commands.takeLast(8).all { it == command })
        }
        assertEquals(16, dependencies.commands.size)
    }

    @ParameterizedTest
    @ValueSource(strings = ["-4", "-6"])
    fun `target loss verifies guard before accepting a retained TUN or exact unreachable result`(family: String) {
        val destination = if (family == "-4") "93.184.216.34" else "2606:4700:4700::1111"
        val dependencies = RouteInspection()
        val routes = listOf("-j", family, "route", "show", "table", "20280")
        val rules = listOf("-j", "-N", family, "rule", "show")
        val lookup = listOf(family, "route", "get", destination)
        val device = if (family == "-6") ",\"dev\":\"lo\"" else ""
        val guard = """{"type":"unreachable","dst":"default","metric":32767$device}"""
        val validRoutes = "[$guard]"
        val validRules = """[{"priority":19000,"src":"all","table":"20280"}]"""
        val baseline = mapOf(
            routes to CommandResult(0, validRoutes),
            rules to CommandResult(0, validRules),
            lookup to CommandResult(2, "RTNETLINK answers: Network is unreachable"),
        )
        dependencies.responses = baseline
        InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, destination)
        for (legitimate in listOf(
            CommandResult(0, "$destination dev ozero-sbox"),
            CommandResult(2, "RTNETLINK answers: No route to host"),
        )) {
            dependencies.responses = baseline + (lookup to legitimate)
            InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, destination)
        }
        for (invalid in listOf(
            CommandResult(0, "$destination dev lab0"),
            CommandResult(2, "RTNETLINK answers: Operation not permitted"),
            CommandResult(1, "RTNETLINK answers: Network is unreachable"),
            CommandResult(2, ""),
        )) {
            dependencies.responses = baseline + (lookup to invalid)
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, destination)
            }
        }
        val split = if (family == "-4") "0.0.0.0/1" else "::/1"
        val expectedRoute = """{"dst":"$split","dev":"ozero-sbox"}"""
        dependencies.responses = baseline + (routes to CommandResult(0, "[$guard,$expectedRoute]"))
        InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, destination)
        for (missing in listOf(
            "[]", "[${guard.replace("32767", "1")}]",
            """[$guard,{"dst":"$destination","dev":"lab0"}]""",
            """[$guard,{"dst":"$destination","dev":"ozero-sbox"}]""",
            """[$guard,{"dst":"$split","dev":"ozero-sbox","nhid":42}]""",
            """[$guard,{"dst":"$split","dev":"ozero-sbox","type":"blackhole"}]""",
            "[$guard,$expectedRoute,$expectedRoute]",
            "[${guard.dropLast(1)},\"from\":\"192.0.2.0/24\"}]",
        )) {
            dependencies.responses = baseline + (routes to CommandResult(0, missing))
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, destination)
            }
        }
        for (wrong in listOf(
            "[]", validRules.replace("19000", "19001"), validRules.replace("20280", "254"),
            validRules.replace("all", "192.0.2.2"),
            """[{"priority":19000,"src":"all","table":"20280","fwmark":"0x10"}]""",
        )) {
            dependencies.responses = baseline + (rules to CommandResult(0, wrong))
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, destination)
            }
        }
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
        for (directory in listOf(null, "", " ")) {
            val smoke = ByeDpiPackageUiSmoke(directory)
            val failure = assertThrows(IllegalStateException::class.java) { smoke.uiSmokeResultPath("rendered") }
            assertEquals("The ByeDPI package UI smoke result directory is unavailable.", failure.message)
        }
        val smoke = ByeDpiPackageUiSmoke("results")
        for (marker in listOf("rendered", "compose-failed")) {
            assertEquals(Path.of("results", marker), smoke.uiSmokeResultPath(marker))
        }
        for (marker in listOf("other", "../rendered", "")) {
            assertThrows(IllegalArgumentException::class.java) { smoke.uiSmokeResultPath(marker) }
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
        var responses: Map<List<String>, CommandResult> = emptyMap()
        val commands = mutableListOf<List<String>>()

        override fun ip(vararg arguments: String): CommandResult {
            commands += arguments.toList()
            return responses[arguments.toList()] ?: response
        }

        override fun pkexecAuthorizationAvailable(): Boolean = error("Unexpected authorization probe")
        override fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean): Nothing =
            error("Unexpected session")
    }

    private companion object {
        const val HELPER_FAILURE = "Linux helper reported a failed operation"
    }
}
