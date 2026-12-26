package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

// In Compose Desktop 1.7.0 SkikoComposeUiTest.waitUntil builds a timeout
// message but keeps rendering. Keep its frame pump, enforce the same deadline.
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.awaitUi(timeoutMillis: Long, condition: () -> Boolean) {
    val start = System.nanoTime()
    val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    waitUntil(timeoutMillis = timeoutMillis) {
        if (condition()) return@waitUntil true
        if (System.nanoTime() - start >= budget) {
            throw AssertionError("Desktop UI condition was not met within $timeoutMillis ms")
        }
        false
    }
}

@OptIn(ExperimentalTestApi::class)
@Timeout(10)
class DesktopUiWaitTest {
    @Test
    fun `an unmet condition fails locally and the next frame can still run`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val failure = assertThrows(AssertionError::class.java) {
            awaitUi(timeoutMillis = 0) { false }
        }
        assertEquals("Desktop UI condition was not met within 0 ms", failure.message)
        var checks = 0
        awaitUi(timeoutMillis = 5_000) { ++checks == 2 }
        assertEquals(2, checks)
    }
}
