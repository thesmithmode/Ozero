package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class RoutingHelperFailureTest {
    @Test
    fun `validation failure is preserved after Linux activation rollback`() {
        val error = IllegalArgumentException("Invalid route plan")
        var stopped = 0
        val failure = assertThrows(IllegalArgumentException::class.java) {
            activateLinuxRouteLease(start = { throw error }, stop = { stopped++ })
        }
        assertSame(error, failure)
        assertEquals(1, stopped)
    }

    @Test
    fun `matcher passes the list path as a single argument and respects the library override`() {
        for (library in listOf(null, Path.of("runtime", "lib"))) {
            val matcher = SingboxRuleSetDomainMatcher(Path.of("sing-box"), library)
            for (matched in listOf(true, false)) {
                val child = MatchProcess(if (matched) "  match rules 1" else "no match rules")
                val actual = matcher.matches("my list.srs", "proxy.example") { builder ->
                    assertEquals(
                        listOf("sing-box", "rule-set", "match", "-f", "binary", "my list.srs", "proxy.example"),
                        builder.command(),
                    )
                    assertTrue(builder.redirectErrorStream())
                    val expected = library?.toString() ?: System.getenv("LD_LIBRARY_PATH")
                    assertEquals(expected, builder.environment()["LD_LIBRARY_PATH"])
                    child
                }
                assertEquals(matched, actual)
                assertFalse(child.destroyed)
            }
        }
    }

    @Test
    fun `matcher discards matching output on failed exit and terminates an overdue child`() {
        val matcher = SingboxRuleSetDomainMatcher(Path.of("sing-box"))
        for (timeout in listOf(true, false)) {
            val child = MatchProcess("match rules 0", timeout, exit = 1)
            val failure = assertThrows(IllegalStateException::class.java) {
                matcher.matches("list.srs", "proxy.example") { child }
            }
            assertTrue(failure.message.orEmpty().contains(if (timeout) "timed out" else "failed"))
            assertEquals(timeout, child.destroyed)
        }
    }

    private class MatchProcess(
        private val output: String,
        private val timedOut: Boolean = false,
        private val exit: Int = 0,
    ) : Process() {
        var destroyed = false
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = output.byteInputStream()
        override fun getErrorStream() = "".byteInputStream()
        override fun waitFor() = error("Unbounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(10L, unit.toSeconds(timeout))
            return !timedOut
        }
        override fun exitValue() = exit
        override fun destroy() {
            destroyed = true
        }
    }
}
