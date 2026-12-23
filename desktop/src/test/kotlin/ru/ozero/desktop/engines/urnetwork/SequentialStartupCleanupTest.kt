package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SequentialStartupCleanupTest {
    @Test
    fun `failed cleanup retains dependent resources and retries from the failed resource`() {
        val calls = mutableListOf<String>()
        val failure = IOException("native release failed")
        var fail = true
        val cleanup = SequentialStartupCleanup(
            listOf(
                AutoCloseable { calls += "bridge" },
                AutoCloseable {
                    calls += "native"
                    if (fail) throw failure
                },
                AutoCloseable { calls += "route" },
            ),
        )

        assertSame(failure, assertThrows(IOException::class.java) { cleanup.close() })
        assertEquals(listOf("bridge", "native"), calls)
        fail = false
        cleanup.close()
        cleanup.close()
        assertEquals(listOf("bridge", "native", "native", "route"), calls)
    }

    @Test
    fun `first failure prevents every later release until retry`() {
        val calls = mutableListOf<Int>()
        var fail = true
        val cleanup = SequentialStartupCleanup(
            (1..3).map { index ->
                AutoCloseable {
                    calls += index
                    if (index == 1 && fail) throw IOException("stop failed")
                }
            },
        )

        assertThrows(IOException::class.java) { cleanup.close() }
        assertEquals(listOf(1), calls)
        fail = false
        cleanup.close()
        assertEquals(listOf(1, 1, 2, 3), calls)
    }
}
