package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.enginesingbox.RoutedProbeResult

@OptIn(ExperimentalTestApi::class)
class SingboxVisibleResultTest {
    @Test
    fun `reordered rows keep the right probe result and selection`() = runComposeUiTest {
        val primary = DesktopSubscriptionProfile("primary", "Primary", "{}")
        val fallback = DesktopSubscriptionProfile("fallback", "Fallback", "{}")
        val group = DesktopSubscriptionGroup("group", "Local results", "", profiles = listOf(primary, fallback))
        var probe by mutableStateOf(SingboxProbePresentation())
        val choices = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(360.dp, 720.dp)) {
                    SingboxProfileSettingsScreen(
                        importInputs = SingboxImportInputs(null, null, null, null, null),
                        connectionSnapshot = SingboxDesktopConnection.Snapshot(
                            DesktopVpnController.State.STOPPED, false, false, null,
                        ),
                        subscriptionState = SingboxSubscriptionState(subscriptions = listOf(group), probe = probe),
                        selection = SingboxSubscriptionSelection(
                            selectedSubscriptionProfileId = primary.id,
                            onSelectSubscriptionProfile = { choices += it.id },
                        ),
                        onImport = { false }, onSaveSelection = {},
                    )
                }
            }
        }
        toggleSingboxGroup(group.id)
        val scroll = onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG)
        fun row(id: String) = onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + group.id + ":" + id)
        scroll.performScrollToKey("profile:group:primary")
        row(primary.id).assert(hasText("Not tested"))
        runOnIdle {
            probe = SingboxProbePresentation(running = true, total = 2, pending = setOf(primary.id, fallback.id))
        }
        row(primary.id).assertIsDisplayed()
        onNodeWithText("Not tested").assertDoesNotExist()
        runOnIdle {
            probe = SingboxProbePresentation(
                results = mapOf(
                    primary.id to DesktopServerProbeResult(reason = RoutedProbeResult.Reason.TIMEOUT),
                    fallback.id to DesktopServerProbeResult(latencyMs = 215L),
                ),
            )
        }
        scroll.performScrollToKey("profile:group:fallback")
        row(fallback.id).assert(hasText("215 ms"))
        scroll.performScrollToKey("profile:group:primary")
        row(primary.id).assert(hasText("Timed out"))
        runOnIdle {
            probe = SingboxProbePresentation(
                results = mapOf(
                    primary.id to DesktopServerProbeResult(latencyMs = 70L),
                    fallback.id to DesktopServerProbeResult(latencyMs = 1_850L),
                ),
            )
        }
        scroll.performScrollToKey("profile:group:primary")
        row(primary.id).assert(hasText("70 ms"))
        scroll.performScrollToKey("profile:group:fallback")
        row(fallback.id).assert(hasText("1850 ms")).performClick()
        assertEquals(listOf(fallback.id), choices)
    }
}
