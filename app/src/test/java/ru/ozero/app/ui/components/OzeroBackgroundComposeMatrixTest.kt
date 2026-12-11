package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.ui.theme.OzeroPalette

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OzeroBackgroundComposeMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `background renders content in every tunnel state and updates between states`() {
        val state = mutableStateOf(OzeroBackgroundState.Off)
        composeRule.setContent {
            OzeroTheme {
                OzeroBackground(state = state.value) {
                    Text("child content")
                }
            }
        }

        listOf(
            OzeroBackgroundState.Off,
            OzeroBackgroundState.Connecting,
            OzeroBackgroundState.Connected,
        ).forEach { next ->
            composeRule.runOnIdle { state.value = next }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("child content").assertIsDisplayed()
        }
    }

    @Test
    fun `theme matrix updates from dark to light color schemes`() {
        val darkTheme = mutableStateOf(true)
        composeRule.setContent {
            OzeroTheme(darkTheme = darkTheme.value) {
                val isDark = MaterialTheme.colorScheme.primary == OzeroPalette.StateConnected
                Text(if (isDark) "dark palette" else "light palette")
            }
        }

        composeRule.onNodeWithText("dark palette").assertIsDisplayed()
        composeRule.runOnIdle { darkTheme.value = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("light palette").assertIsDisplayed()
    }
}
