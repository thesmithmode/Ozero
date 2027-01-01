package ru.ozero.app.ui.onboarding

import android.app.Application
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnboardingPagerStateTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun errorAndNavigationFollowExternalStateAcrossPageChanges() {
        val page = mutableIntStateOf(0)
        val enabled = mutableStateOf(false)
        val error = mutableStateOf<String?>("Import failed")
        var finishes = 0
        val labels = OnboardingLabels(
            "Language", "Choose language", "Intro", "Introduction", "Backup", "Restore backup",
            "Permissions", "Permission details", "Skip", "Next", "Finish", "Backup screen", "Import", "Export",
        )
        rule.setContent {
            SharedOnboardingScreen(
                pageIndex = page.intValue,
                currentLocaleTag = null,
                locales = listOf(null to "System"),
                labels = labels,
                actions = OnboardingActions({}, {}, {}, { finishes++ }, {}),
                busy = false,
                importEnabled = false,
                navigationEnabled = enabled.value,
                snackbar = remember { SnackbarHostState() },
                error = error.value,
            )
        }
        rule.onNodeWithText("Language").assertIsDisplayed()
        rule.onNodeWithText("Import failed").assertIsDisplayed()
        rule.onNodeWithTag("onboarding_skip").assertIsNotEnabled()
        rule.onNodeWithTag("onboarding_next").assertIsNotEnabled()
        rule.runOnIdle {
            error.value = null
            enabled.value = true
            page.intValue = 3
        }
        rule.onNodeWithText("Import failed").assertDoesNotExist()
        rule.onNodeWithText("Permissions").assertIsDisplayed()
        rule.onNodeWithTag("onboarding_finish").assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(1, finishes) }
    }
}
