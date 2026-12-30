package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
internal class MainOrchestrationWaitTest : MainOrchestrationFixture() {
    @Test
    fun `state wait rejects a successful observation that finishes after the deadline`() {
        runComposeUiTest {
            mainClock.autoAdvance = false
            val clock = TestTimeSource()
            val start = clock.markNow()
            assertThrows(TimeoutException::class.java) {
                awaitState(timeoutMillis = 10, timeSource = clock) {
                    clock += 11.milliseconds
                    true
                }
            }
            assertEquals(11.milliseconds, start.elapsedNow())
        }
    }

    @Test
    fun `expired state wait cannot accept a later observation`() {
        runComposeUiTest {
            mainClock.autoAdvance = false
            var observations = 0
            assertThrows(TimeoutException::class.java) {
                awaitState(timeoutMillis = 0) {
                    observations++
                    observations > 1
                }
            }
            assertEquals(1, observations)
        }
    }
}
