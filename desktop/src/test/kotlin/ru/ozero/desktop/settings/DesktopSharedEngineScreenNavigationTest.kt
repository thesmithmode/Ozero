package ru.ozero.desktop.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.FptnScreenLifecycleFixture
import ru.ozero.app.ui.settings.engines.GfVpnSettingsNavigationFixture
import ru.ozero.app.ui.settings.engines.checkFptnTokenRemoval
import ru.ozero.app.ui.settings.engines.selectFptnSouth
import kotlin.test.assertEquals
import ru.ozero.app.ui.settings.engines.checkGfVpnSettingsNavigation

@OptIn(ExperimentalTestApi::class)
class DesktopSharedEngineScreenNavigationTest {
    @Test
    fun tokenRemovalClosesFptnPicker() = runComposeUiTest {
        val fixture = FptnScreenLifecycleFixture()
        setContent { fixture.Content() }
        checkFptnTokenRemoval("Token required") { hasToken -> runOnIdle { fixture.hasToken = hasToken } }
        assertEquals("Automatic", fixture.picked)
        runOnIdle { fixture.enabled = false }
        onNodeWithTag("fptn_server_list").assert(!hasClickAction())
        runOnIdle { fixture.enabled = true }
        selectFptnSouth()
        onNodeWithTag("fptn_no_token", useUnmergedTree = true).assertTextContains("South")
        assertEquals("South", fixture.picked)
    }

    @Test
    fun gfVpnAdvancedListReplacesMainActionsButKeepsHeader() = runComposeUiTest {
        val fixture = GfVpnSettingsNavigationFixture(dedicatedPage = false)
        setContent { fixture.Content() }
        checkGfVpnSettingsNavigation(dedicatedPage = false)
    }

    @Test
    fun dedicatedGfVpnAdvancedPageDoesNotKeepMainActions() = runComposeUiTest {
        val fixture = GfVpnSettingsNavigationFixture(dedicatedPage = true)
        setContent { fixture.Content() }
        checkGfVpnSettingsNavigation(dedicatedPage = true)
    }
}
