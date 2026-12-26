package ru.ozero.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class LinuxAuthOverlayTest {
    @Test
    fun enterSubmitsAndClearsTheTransferredArray() = runComposeUiTest {
        var received = ""
        var transferred: CharArray? = null
        setContent {
            OzeroDesktopTheme {
                LinuxAuthOverlayContent("Password:", null, false, {}, {
                    received = it.concatToString()
                    transferred = it
                })
            }
        }
        onNode(hasSetTextAction()).performTextInput("secret")
        onNode(hasSetTextAction()).performKeyInput {
            keyDown(Key.Enter)
            keyUp(Key.Enter)
        }
        assertEquals("secret", received)
        assertEquals("\u0000".repeat(6), transferred!!.concatToString())
    }

    @Test
    fun retryNoticeAndPersistentAuthorizationLabelAreVisible() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                LinuxAuthOverlayContent(
                    prompt = "Password:",
                    identityCaption = null,
                    echo = false,
                    onCancel = {},
                    onSubmit = {},
                    retryNotice = "Authentication failed. Try again.",
                    confirmLabel = "Authorize and remember",
                )
            }
        }
        onNodeWithText("Authentication failed. Try again.").assertExists()
        onNodeWithText("Authorize and remember").assertExists()
    }

    @Test
    fun emptyAnswerDoesNotSubmitOrCancel() = runComposeUiTest {
        var cancelled = 0
        var submitted = 0
        setContent {
            OzeroDesktopTheme {
                LinuxAuthOverlayContent("Password:", null, false, { cancelled++ }, { submitted++ })
            }
        }
        onNodeWithText("Authorize and remember").assertIsNotEnabled()
        onNode(hasSetTextAction()).performKeyInput {
            keyDown(Key.Enter)
            keyUp(Key.Enter)
        }
        assertEquals(0, submitted)
        assertEquals(0, cancelled)
    }

    @Test
    fun escapeCancelsWithoutSubmitting() = runComposeUiTest {
        var cancelled = 0
        var submitted = 0
        setContent {
            OzeroDesktopTheme {
                LinuxAuthOverlayContent("Password:", null, false, { cancelled++ }, { submitted++ })
            }
        }
        onNode(hasSetTextAction()).performTextInput("secret")
        onNode(hasSetTextAction()).performKeyInput {
            keyDown(Key.Escape)
            keyUp(Key.Escape)
        }
        assertEquals(1, cancelled)
        assertEquals(0, submitted)
    }

    @Test
    fun cancelButtonCancelsWithoutSubmitting() = runComposeUiTest {
        var cancelled = 0
        var submitted = 0
        setContent {
            OzeroDesktopTheme {
                LinuxAuthOverlayContent("Password:", null, false, { cancelled++ }, { submitted++ })
            }
        }
        onNode(hasSetTextAction()).performTextInput("secret")
        onNodeWithText("Отмена").performClick()
        assertEquals(1, cancelled)
        assertEquals(0, submitted)
    }

    @Test
    fun tabKeepsKeyboardFocusInPrompt() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                LinuxAuthOverlayContent("Password:", null, true, {}, {})
            }
        }
        onNode(hasSetTextAction()).performKeyInput {
            keyDown(Key.Tab)
            keyUp(Key.Tab)
        }
        onNode(hasSetTextAction()).performTextInput("x")
        onNode(hasSetTextAction()).assertTextContains("x")
    }
}
