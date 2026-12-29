package ru.ozero.app.ui.about

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AboutScreenMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun backControlHasLocalizedDescriptionAndReturns() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var backs = 0
        composeRule.setContent { OzeroTheme { AboutScreen(onBack = { backs++ }) } }

        composeRule.onNodeWithContentDescription(context.getString(R.string.settings_back))
            .assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun aboutScreenPresentsVersionAndCommunityDestination() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            OzeroTheme {
                AboutScreen(onBack = {})
            }
        }

        composeRule.onNodeWithTag("about").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.about_title)).assertIsDisplayed()
        composeRule.onNodeWithText(
            context.getString(R.string.about_version, ru.ozero.app.BuildConfig.VERSION_NAME),
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("about_telegram").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.about_telegram_channel)).assertIsDisplayed()
    }
}
