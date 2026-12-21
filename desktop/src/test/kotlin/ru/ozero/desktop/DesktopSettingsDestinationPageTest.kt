package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.desktopGfVpnRuntimeNotice

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsDestinationPageTest {
    @Test
    fun `each platform independent destination shows its title and matching guidance`() = runComposeUiTest {
        val destinations = SettingsDestination.entries.filterNot { it == SettingsDestination.Urnetwork }
        val selected = mutableStateOf(destinations.first())

        setContent {
            Box(Modifier.size(720.dp, 480.dp)) {
                OzeroDesktopTheme {
                    SettingsDestinationPage(selected.value)
                }
            }
        }

        destinations.forEach { destination ->
            runOnIdle { selected.value = destination }

            onNodeWithText(destination.title).assertIsDisplayed()
            onNodeWithText(destination.guidance()).assertIsDisplayed()
        }
    }

    private fun SettingsDestination.guidance(): String = when (this) {
        SettingsDestination.GfVpn -> desktopGfVpnRuntimeNotice(GfVpnV2Runtime.bundled().supported, "ru")
        SettingsDestination.TelegramWss -> DESKTOP_TGWSS_BLOCKER_UI
        SettingsDestination.Urnetwork -> error("Platform specific destination is excluded from this test")
        else -> "Для этого раздела доступен отдельный экран настроек."
    }
}
