package ru.ozero.desktop.settings

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.window.WindowExceptionHandler
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.awaitUi

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class DesktopApplicationExceptionUiTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `Compose effect failures reach sanitized production diagnostics`() {
        val store = DesktopLogStore(tempDir.resolve("compose.log"))
        val failure = IllegalStateException("password=compose-secret-value")
        val delegated = CompletableFuture<Throwable>()
        var window: ComposeWindow? = null
        try {
            SwingUtilities.invokeAndWait {
                window = ComposeWindow().apply {
                    exceptionHandler = DesktopApplicationExceptionLogging.composeWindowExceptionHandler(
                        store,
                        WindowExceptionHandler { delegated.complete(it) },
                    )
                    setSize(160, 120)
                    setContent {
                        LaunchedEffect(Unit) { throw failure }
                    }
                    isVisible = true
                }
            }

            assertSame(failure, delegated.get(10, TimeUnit.SECONDS))
            val log = store.readRecent().joinToString("\n")
            assertTrue(log.contains("Unhandled Compose window failure"))
            assertTrue(log.contains("failure: java.lang.IllegalStateException"))
            assertTrue(log.contains("DesktopApplicationExceptionUiTest"))
            assertFalse(log.contains("compose-secret-value"))
        } finally {
            SwingUtilities.invokeAndWait { window?.dispose() }
        }
    }

    @Test
    fun `remembered Compose scope failures reach sanitized production diagnostics`() = runComposeUiTest {
        val store = DesktopLogStore(tempDir.resolve("compose-scope.log"))
        val failure = IllegalStateException("password=compose-scope-secret-value")
        setContent {
            val handler = remember(store) { DesktopApplicationExceptionLogging.coroutineExceptionHandler(store) }
            val scope = rememberCoroutineScope { handler }
            LaunchedEffect(scope) { scope.launch { throw failure } }
        }

        awaitUi(timeoutMillis = 5_000) {
            val entries = store.readRecent()
            entries.any { it.contains("Unhandled coroutine failure") } &&
                entries.any { it.contains("failure: java.lang.IllegalStateException") } &&
                entries.any { it.contains("DesktopApplicationExceptionUiTest") }
        }

        val log = store.readRecent().joinToString("\n")
        assertTrue(log.contains("Unhandled coroutine failure"))
        assertTrue(log.contains("DesktopApplicationExceptionUiTest"))
        assertFalse(log.contains("compose-scope-secret-value"))
    }
}
