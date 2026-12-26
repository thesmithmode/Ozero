package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.FptnServersComparisonFixture
import ru.ozero.app.ui.settings.engines.fptnCountryFlag
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class FptnServersComparisonScreenshotTest {
    @Test
    fun fptnCountryCodesUseSharedFlags() {
        assertEquals("🇩🇪", fptnCountryFlag("de"))
        assertEquals("", fptnCountryFlag(null))
        assertEquals("", fptnCountryFlag("1!"))
    }

    @Test
    fun sharedFptnServerChoicesAt360Dp() = runComposeUiTest {
        val selected = mutableStateOf("Automatic")
        setContent { OzeroDesktopTheme(languageTag = "en") { FptnServersComparisonFixture(selected) } }
        val viewport = onNodeWithTag("fptn_servers_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "fptn-servers-shared-360.png")
        onNodeWithTag("fptn_server_auto").assertIsSelected()
        onNodeWithTag("fptn_fixture_South").performClick().assertIsSelected()
        assertEquals("South", selected.value)
    }

    @Test
    fun fptnServerChoicesRemainKeyedAndScrollable() = runComposeUiTest {
        val selected = mutableStateOf("Automatic")
        val names = mutableStateOf((1..20).map { "Server $it" })
        setContent { OzeroDesktopTheme { FptnServersComparisonFixture(selected, names.value) } }
        onNodeWithTag("fptn_fixture_Server 20").performScrollTo().performClick().assertIsSelected()
        runOnIdle { names.value = names.value.reversed() }
        onNodeWithTag("fptn_fixture_Server 20").performScrollTo().assertIsSelected()
    }
}
