package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProxyEndpointContentTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `customized card copies the current endpoint`() {
        val port = mutableStateOf(1080)
        val copied = mutableListOf<Int>()
        composeRule.setContent {
            OzeroTheme {
                val currentPort = port.value
                ProxyEndpointContent(
                    title = "Proxy",
                    type = "SOCKS5",
                    host = "127.0.0.1",
                    port = "$currentPort",
                    copyLabel = "Copy",
                    hint = "Local endpoint",
                    onCopy = { copied += currentPort },
                    modifier = Modifier.testTag("custom-proxy"),
                    containerColor = Color.Black,
                    textColor = Color.White,
                    hintColor = Color.Gray,
                )
            }
        }

        composeRule.onNodeWithTag("custom-proxy").assertIsDisplayed()
        listOf("Proxy", "SOCKS5", "127.0.0.1", "1080", "Local endpoint").forEach {
            composeRule.onNodeWithText(it).assertIsDisplayed()
        }
        composeRule.onNodeWithText("Copy").performClick()
        composeRule.runOnIdle { port.value = 8080 }
        composeRule.onNodeWithText("8080").assertIsDisplayed()
        composeRule.onNodeWithText("Copy").performClick()
        composeRule.runOnIdle { assertEquals(listOf(1080, 8080), copied) }
    }
}
