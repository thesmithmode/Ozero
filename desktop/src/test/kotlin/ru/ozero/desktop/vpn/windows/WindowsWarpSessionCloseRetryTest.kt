package ru.ozero.desktop.vpn.windows

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class WindowsWarpSessionCloseRetryTest {
    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun `close retries partial recovery until success and then becomes idle`(failures: Int) {
        val tunnel = "ozero123456789"
        val problem = IOException("service recovery pending")
        val calls = mutableListOf<String>()
        val session = WindowsAmneziaWarpSessionProvider.WindowsAmneziaWarpSession(tunnel) { name ->
            calls += name
            if (calls.size <= failures) throw problem
        }

        repeat(failures) {
            assertSame(problem, assertThrows(IOException::class.java) { session.close() })
        }
        repeat(3) { session.close() }
        assertEquals(List(failures + 1) { tunnel }, calls)
    }
}
