package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection

@OptIn(ExperimentalTestApi::class)
class UrnetworkDesktopLocalizationTest {
    @Test
    fun `network choices and browser error render translations in every language`() = runComposeUiTest {
        val keys = listOf("ur_unmetered_network", "ur_any_network", "ur_open_failed")
        val unmetered = desktopUrnetworkLabels.getValue("ur_unmetered_network")
        assertEquals("Uniquement sur une connexion non limitée en données", unmetered["fr"])
        assertEquals("Somente em conexão não limitada por dados", unmetered["pt"])
        assertEquals("仅在非按流量计费的网络上", unmetered["zh-CN"])
        var language by mutableStateOf("en")
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                CompositionLocalProvider(
                    LocalUriHandler provides object : UriHandler {
                        override fun openUri(uri: String) {
                            error("unavailable")
                        }
                    },
                ) {
                    Box(Modifier.size(460.dp, 900.dp)) {
                        UrnetworkDesktopSettingsScreen(
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.CONNECTED, null,
                            ),
                            runtimeSupported = true,
                        )
                    }
                }
            }
        }
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            val translations = keys.associateWith { key ->
                val value = requireNotNull(desktopUrnetworkLabels[key]?.get(tag)) { "$tag: $key" }
                assertTrue(value.isNotBlank(), "$tag: $key")
                if (tag != "en") {
                    assertNotEquals(desktopUrnetworkLabels.getValue(key).getValue("en"), value, "$tag: $key")
                }
                value
            }
            runOnIdle { language = tag }
            val scroll = onNodeWithTag("urnetwork_desktop_settings")
            scroll.performScrollToIndex(1)
            keys.take(2).forEach { key ->
                onNodeWithText(translations.getValue(key)).performScrollTo().assertIsDisplayed()
            }
            onNodeWithTag("urnetwork_check_ip").performScrollTo().assertIsDisplayed().performClick()
            onNodeWithText(translations.getValue("ur_open_failed")).performScrollTo().assertIsDisplayed()
        }
    }
}
