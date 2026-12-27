package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopLogsScreen
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopLogEntryRowTest {
    @ParameterizedTest
    @ValueSource(ints = [320, 360, 460, 700])
    fun `masked long log is bounded at different widths`(width: Int) = runComposeUiTest {
        val raw = "2026-12-08T10:00:00Z ERROR [Desktop] vless://secret@example.invalid " + "part.".repeat(100)
        val entry = checkNotNull(DesktopLogFilter.parse(raw))
        assertTrue("secret" !in entry.message)
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(width.dp, 600.dp).testTag("viewport"),
                    entries = listOf(raw), error = null, actionMessage = null, logLocation = "log",
                    onRefresh = {}, onClear = {}, onCopy = {}, onExport = {},
                )
            }
        }
        val viewport = onNodeWithTag("viewport").getUnclippedBoundsInRoot()
        val message = onNodeWithText(entry.message).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(message.left >= viewport.left && message.right <= viewport.right)
        assertTrue(message.bottom - message.top > 0.dp && message.bottom - message.top <= 40.dp)
    }
}
