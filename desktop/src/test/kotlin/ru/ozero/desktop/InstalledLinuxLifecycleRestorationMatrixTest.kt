package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.CommandResult

class InstalledLinuxLifecycleRestorationMatrixTest {
    private class Broker(private val exited: Boolean) : Process() {
        var waited = false
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = if (exited) 0 else 1
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            check(timeout == 10L && unit == TimeUnit.SECONDS)
            waited = true
            return exited
        }
        override fun exitValue() = if (exited) 0 else throw IllegalThreadStateException()
        override fun destroy() = Unit
    }

    private class Lab : InstalledLinuxVpnLifecycleSmoke.RunDependencies {
        override val osName = "Linux"
        override val helperAvailable = true
        var changed = false
        var failedCommand: String? = null
        val commands = mutableListOf<String>()

        override fun ip(vararg arguments: String): CommandResult {
            val command = arguments.joinToString(" ")
            commands += command
            if (command == failedCommand) return CommandResult(1, "inspection failed")
            val result = if (changed && command == "-6 -j rule show") {
                """[{"priority":100,"table":"private-value"}]"""
            } else {
                "[]"
            }
            return CommandResult(0, result)
        }

        override fun pkexecAuthorizationAvailable(): Boolean = error("Unexpected authorization")
        override fun openSession(
            initialNetwork: List<String>,
            pkexecAuthorized: Boolean,
        ): InstalledLinuxVpnLifecycleSmoke.LifecycleSession = error("Unexpected session")
    }

    @Test
    fun `every snapshot command failure prevents a restoration claim`() {
        val commands = listOf(
            "-j link show", "-4 -j route show table all", "-6 -j route show table all",
            "-4 -j rule show", "-6 -j rule show",
        )
        for (command in commands) {
            val lab = Lab().apply { failedCommand = command }
            var exercised = false
            assertThrows(IllegalStateException::class.java) {
                verifyIsolatedNetworkRestoration(lab, "Policy") {
                    exercised = true
                    null
                }
            }
            assertFalse(exercised)
            assertEquals(command, lab.commands.last())
        }
    }

    @Test
    fun `a failed exercise still checks all network state and preserves the primary error`() {
        val lab = Lab()
        val primary = IllegalArgumentException("exercise failed")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            verifyIsolatedNetworkRestoration(lab, "Policy") {
                lab.changed = true
                throw primary
            }
        }
        assertSame(primary, failure)
        assertEquals(10, lab.commands.size)
        val restoration = failure.suppressed.single()
        assertEquals(true, restoration.message.orEmpty().contains("ipv6-rules"))
        assertFalse(restoration.message.orEmpty().contains("private-value"))
    }

    @Test
    fun `broker exit and network restoration are independently required`() {
        for (exited in listOf(false, true)) {
            for (changed in listOf(false, true)) {
                val lab = Lab()
                val broker = Broker(exited)
                val result = runCatching {
                    verifyIsolatedNetworkRestoration(lab, "Policy") {
                        lab.changed = changed
                        broker
                    }
                }
                assertEquals(exited && !changed, result.isSuccess)
                assertEquals(true, broker.waited)
                assertEquals(10, lab.commands.size)
                if (!exited) {
                    assertEquals("Policy helper broker did not exit", result.exceptionOrNull()?.message)
                    assertEquals(if (changed) 1 else 0, result.exceptionOrNull()?.suppressed?.size)
                }
            }
        }
    }

    @Test
    fun `cleanup executes every action and never suppresses an exception onto itself`() {
        val primary = IllegalStateException("primary")
        val secondary = IllegalArgumentException("secondary")
        val calls = mutableListOf<Int>()
        val failure = assertThrows(IllegalStateException::class.java) {
            withSmokeCleanup(
                {
                    calls += 1
                    throw primary
                },
                {
                    calls += 2
                    throw secondary
                },
                { calls += 3 },
            ) {
                throw primary
            }
        }
        assertSame(primary, failure)
        assertEquals(listOf(secondary), failure.suppressed.toList())
        assertEquals(listOf(1, 2, 3), calls)
    }

    @Test
    fun `first cleanup failure is primary after a successful exercise`() {
        val first = IllegalStateException("first")
        val second = IllegalArgumentException("second")
        val failure = assertThrows(IllegalStateException::class.java) {
            withSmokeCleanup({ throw first }, { throw second }) {}
        }
        assertSame(first, failure)
        assertEquals(listOf(second), failure.suppressed.toList())
    }
}
