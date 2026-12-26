package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopLogEntryRowTest {
    @Test
    fun `narrow warning keeps bounded component and full level visible before the message`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.width(296.dp)) {
                    DesktopLogEntryRow(
                        "2026-12-06T14:00:00Z", "Linux helper broker", DesktopLogStore.Level.WARN, "retrying",
                    )
                }
            }
        }

        fun bounds(text: String) = onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val component = bounds("Linux helper")
        onNodeWithText("Linux helper broker").assertDoesNotExist()
        val warning = bounds("Предупреждение")
        val message = bounds("retrying")
        assertTrue(warning.top >= component.bottom)
        assertTrue(message.top >= warning.bottom)
    }

    @Test
    fun `portrait log uses full width below metadata at 540 dp`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.width(540.dp)) {
                    DesktopLogEntryRow("2026-12-06T14:00:00Z", "Desktop", DesktopLogStore.Level.ERROR, "failed")
                }
            }
        }
        val component = onNodeWithText("Desktop").fetchSemanticsNode().boundsInRoot
        val message = onNodeWithTag(DESKTOP_LOG_ENTRY_MESSAGE_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(message.top >= component.bottom)
        assertTrue(message.width > component.width * 3)
    }

    @Test
    fun `wide log row aligns the message with its metadata`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.width(640.dp)) {
                    DesktopLogEntryRow("2026-12-06T14:00:00Z", "Desktop", DesktopLogStore.Level.INFO, "connected")
                }
            }
        }

        val component = onNodeWithText("Desktop").fetchSemanticsNode().boundsInRoot
        val message = onNodeWithTag(DESKTOP_LOG_ENTRY_MESSAGE_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(message.left > component.right)
        assertTrue(message.top == component.top)
    }

    @Test
    fun `masked long log remains bounded and complete at 360 dp`() = runComposeUiTest {
        val raw = "2026-12-08T10:00:00Z ERROR [Desktop] vless://secret@example.invalid " + "part.".repeat(100)
        val entry = checkNotNull(DesktopLogFilter.parse(raw))
        assertTrue("secret" !in entry.message)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.width(360.dp).testTag("log-360-viewport")) {
                    DesktopLogEntryRow(entry.timestamp, entry.component, entry.level, entry.message)
                }
            }
        }
        val viewport = onNodeWithTag("log-360-viewport").getUnclippedBoundsInRoot()
        val message = onNodeWithTag(DESKTOP_LOG_ENTRY_MESSAGE_TAG).getUnclippedBoundsInRoot()
        assertTrue(message.left >= viewport.left && message.right <= viewport.right)
        assertTrue(message.bottom - message.top > 60.dp)
        onNodeWithText(entry.message).assertExists()
    }

    @Test
    fun `log message wraps below metadata at narrow window width`() = runComposeUiTest {
        val message = (1..24).joinToString(" ") { "diagnostic-message-$it" }
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.width(460.dp)) {
                    DesktopLogEntryRow(
                        timestamp = "2026-12-06T14:00:00Z",
                        component = "Linux helper broker",
                        level = DesktopLogStore.Level.ERROR,
                        message = message,
                    )
                }
            }
        }

        val messageNode = onNodeWithTag(DESKTOP_LOG_ENTRY_MESSAGE_TAG)
        messageNode.assertIsDisplayed()
        onNodeWithText("Ошибка").assertExists()
        assertTrue(messageNode.fetchSemanticsNode().boundsInRoot.height > 60f)
    }
}
