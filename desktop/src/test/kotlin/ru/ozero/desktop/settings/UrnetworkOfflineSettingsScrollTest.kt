package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection

@OptIn(ExperimentalTestApi::class)
class UrnetworkOfflineSettingsScrollTest {
    @ParameterizedTest
    @ValueSource(ints = [480, 720, 960])
    fun disconnectedSettingsReachTheExistingIpCheck(height: Int) = runDesktopComposeUiTest(
        width = 360,
        height = height,
    ) {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                OzeroDesktopTheme(languageTag = "en") {
                    Box(Modifier.size(360.dp, height.dp).testTag("offline_viewport")) {
                        UrnetworkDesktopSettingsScreen(
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.STOPPED, null,
                            ),
                            runtimeSupported = true,
                        )
                    }
                }
            }
        }
        val viewport = onNodeWithTag("offline_viewport").assertIsDisplayed()
        val check = onNodeWithTag("urnetwork_check_ip")
        if (height == 960) check.assertIsDisplayed()
        if (!check.isDisplayed()) {
            viewport.performMouseInput {
                moveTo(center)
                repeat(8) { scroll(100f) }
            }
            waitForIdle()
        }
        runOnIdle { assertEquals(emptyList<String>(), opened) }
        check.assertIsDisplayed().performMouseInput { click() }
        runOnIdle { assertEquals(listOf("https://ur.io/ip"), opened) }
    }
}
