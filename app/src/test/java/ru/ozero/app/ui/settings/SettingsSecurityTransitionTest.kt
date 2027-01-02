package ru.ozero.app.ui.settings

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSecurityTransitionTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun killSwitchConfirmationShowsBannerAndDismissalSurvivesToggle() {
        val checked = mutableStateOf(false)
        val dismissed = mutableStateOf(false)
        val changes = mutableListOf<Boolean>()
        var configured = 0
        val auto = SettingsSwitchOption("Auto", "", false, {}, tag = "auto")
        rule.setContent {
            OzeroTheme {
                Column {
                    SettingsSecurityContent(
                        SettingsSecurityContentModel(
                            heading = "Security",
                            autoStart = auto,
                            killSwitch = SettingsSwitchOption(
                                "Kill", "", checked.value, { changes += it }, tag = "kill",
                            ),
                            alwaysOn = AlwaysOnVpnModel(
                                dismissed.value, "Banner", "Body", "Configure",
                                onDismiss = { dismissed.value = true },
                                onConfigure = { configured++ },
                            ),
                        ),
                    )
                }
            }
        }
        val toggle = rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("kill")))
        toggle.assertIsOff().performClick()
        rule.onNodeWithText("Banner").assertDoesNotExist()
        rule.runOnIdle { checked.value = true }
        toggle.assertIsOn()
        rule.onNodeWithText("Configure").performClick()
        rule.runOnIdle { dismissed.value = true }
        rule.onNodeWithText("Banner").assertDoesNotExist()
        toggle.performClick()
        rule.runOnIdle { checked.value = false }
        toggle.performClick()
        rule.runOnIdle { checked.value = true }
        rule.onNodeWithText("Banner").assertDoesNotExist()
        rule.runOnIdle {
            assertEquals(listOf(true, false, true), changes)
            assertEquals(1, configured)
        }
    }
}
