package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class OnboardingProductionScreenshotTest {
    @Test
    fun productionAdapterKeepsImportAndNavigationAt360() = runComposeUiTest {
        var imports = 0
        var completed = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("onboarding-viewport")) {
                    DesktopOnboardingScreen(false, null, { imports++ }, onComplete = {
                        completed++
                        true
                    })
                }
            }
        }
        val viewport = onNodeWithTag("onboarding-viewport").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "onboarding-language-360x640.png")
        repeat(2) { onNodeWithTag("onboarding_next").performClick() }
        onNodeWithText("Загрузка из резервной копии").assertIsDisplayed()
        onNodeWithText("Экспортировать настройки").assertDoesNotExist()
        saveComparisonScreenshot(viewport, "onboarding-backup-360x640.png")
        onNodeWithText("Импортировать настройки").performClick()
        runOnIdle { assertEquals(1, imports) }
        onNodeWithTag("onboarding_next").performClick()
        onNodeWithTag("onboarding_finish").performClick()
        runOnIdle { assertEquals(1, completed) }
    }
}
