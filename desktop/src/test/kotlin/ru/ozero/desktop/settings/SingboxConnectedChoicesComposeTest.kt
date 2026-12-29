package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.saveComparisonScreenshot
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

@OptIn(ExperimentalTestApi::class)
class SingboxConnectedChoicesComposeTest {
    @Test
    fun connectedChoicesUseTheProductionScreen() = runComposeUiTest {
        val ids = mutableStateOf(listOf("2", "3"))
        val automatic = mutableStateOf(false)
        val events = mutableListOf<String>()
        val group = DesktopSubscriptionGroup(
            id = "8", name = "Fixture subscription", url = "https://example.org/sub",
            profiles = listOf("Primary", "Berlin", "Tokyo", "Paris").mapIndexed { i, name ->
                DesktopSubscriptionProfile((i + 1).toString(), name, "{}")
            },
        )
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(360.dp, 720.dp).testTag("connected-singbox")) {
                    SingboxProfileSettingsScreen(
                        importInputs = SingboxImportInputs(null, null, null, null, null),
                        connectionSnapshot = SingboxDesktopConnection.Snapshot(State.VERIFIED, false, false, null),
                        subscriptionState = SingboxSubscriptionState(subscriptions = listOf(group)),
                        selection = SingboxSubscriptionSelection(
                            selectedSubscriptionProfileId = if (automatic.value) "-1" else "1",
                            automaticSelected = automatic.value, chainProfileIds = ids.value,
                            byeDpiChainAvailable = true,
                            onSelectAutomatic = {
                                events += "auto"
                                automatic.value = true
                            },
                            onChainProfileToggle = { id, add ->
                                events += "${if (add) "add" else "remove"}:$id"
                                ids.value = if (add) ids.value + id else ids.value - id
                            },
                            onMoveChainProfile = { id, delta ->
                                events += "move:$id:$delta"
                                ids.value = ids.value.reversed()
                            },
                        ),
                        onImport = { false }, onSaveSelection = {},
                    )
                }
            }
        }
        toggleSingboxGroup(group.id)
        onNodeWithTag("singbox_bye_dpi_chain").assertIsNotEnabled()
        onNodeWithTag("singbox_auto_mode_item").assertIsEnabled()
        onNodeWithTag("singbox_chain_add").assertIsEnabled()
        saveComparisonScreenshot(onNodeWithTag("connected-singbox"), "singbox-chain-360.png")
        onNodeWithTag("desktop-singbox-chain-2-down").performClick()
        onNodeWithTag("desktop-singbox-chain-3-remove").performClick()
        onNodeWithTag("singbox_chain_add").performClick()
        onNodeWithTag("singbox_chain_choice_4").performClick()
        onNodeWithTag("singbox_auto_mode_item").performClick()
        assertEquals(listOf("move:2:1", "remove:3", "add:4", "auto"), events)
        assertEquals(listOf("2", "4"), ids.value)
        saveComparisonScreenshot(onNodeWithTag("connected-singbox"), "singbox-connected-chain-after-360.png")
    }
}
