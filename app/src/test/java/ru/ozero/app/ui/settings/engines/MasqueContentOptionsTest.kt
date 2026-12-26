package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MasqueContentOptionsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun explicitAndDefaultTermsAndBusyStateRetainTheirRealActions() {
        val mode = mutableIntStateOf(0)
        val events = mutableListOf<String>()
        val labels = MasqueLabels(
            summary = "Summary", registered = "Registered", notRegistered = "Not registered", working = "Working",
            register = "Register", clear = "Clear", clearWarning = "Really clear?", transport = "Transport",
            auto = "Auto", autoEnabled = "Use auto", consent = "Consent", terms = "Terms",
            accept = "Accept", cancel = "Cancel",
        )
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                events += "default terms"
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                OzeroTheme {
                    MasqueSettingsContent(
                        labels = labels,
                        registered = mode.intValue == 3,
                        enabled = mode.intValue != 2,
                        busy = mode.intValue == 2,
                        canClear = mode.intValue == 3,
                        error = if (mode.intValue == 2) "Network error" else null,
                        transport = MasqueChoice.AUTO,
                        autoEnabled = true,
                        onRegister = { events += "register" },
                        onClear = { events += "clear" },
                        onTransport = {},
                        onAuto = {},
                        modifier = Modifier.testTag("masque-content"),
                        scrollState = rememberScrollState(),
                        openTerms = if (mode.intValue == 1) {
                            { events += "custom terms" }
                        } else {
                            null
                        },
                    )
                }
            }
        }
        rule.onNodeWithTag("masque-content").assertIsDisplayed()
        rule.onNodeWithText("Register").assertIsEnabled().performClick()
        rule.onNodeWithText("Terms").performClick()
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { mode.intValue = 1 }
        rule.onNodeWithText("Register").performClick()
        rule.onNodeWithText("Terms").performClick()
        rule.onNodeWithText("Accept").performClick()
        rule.runOnIdle { mode.intValue = 2 }
        rule.onNodeWithText("Working").assertIsDisplayed()
        rule.onNodeWithText("Network error").assertIsDisplayed()
        rule.onNodeWithText("Register").assertIsNotEnabled()
        rule.runOnIdle { mode.intValue = 3 }
        rule.onNodeWithText("Registered").assertIsDisplayed()
        rule.onNodeWithText("Register").assertIsNotEnabled()
        rule.onNodeWithText("Clear").performScrollTo().performClick()
        rule.onNodeWithTag("masque_confirm_clear").performClick()
        assertEquals(listOf("default terms", "custom terms", "register", "clear"), events)
    }
}
