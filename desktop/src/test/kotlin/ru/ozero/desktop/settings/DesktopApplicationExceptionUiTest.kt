package ru.ozero.desktop.settings

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalTestApi::class)
class DesktopApplicationExceptionUiTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `Compose scoped coroutine failures retain sanitized production diagnostics`() = runComposeUiTest {
        val store = DesktopLogStore(tempDir.resolve("compose.log"))
        val failure = IllegalStateException("password=compose-secret-value")
        setContent {
            val handler = remember(store) { DesktopApplicationExceptionLogging.coroutineExceptionHandler(store) }
            val scope = rememberCoroutineScope { handler }
            LaunchedEffect(scope) {
                scope.launch { throw failure }
            }
        }

        waitUntil(timeoutMillis = 5_000) {
            val entries = store.readRecent()
            entries.any { it.contains("Unhandled coroutine failure") } &&
                entries.any { it.contains("failure: java.lang.IllegalStateException") } &&
                entries.any { it.contains("DesktopApplicationExceptionUiTest") }
        }

        val log = store.readRecent().joinToString("\n")
        assertTrue(log.contains("failure: java.lang.IllegalStateException"))
        assertTrue(log.contains("DesktopApplicationExceptionUiTest"))
        assertFalse(log.contains("compose-secret-value"))
    }
}
