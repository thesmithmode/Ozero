package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingPresets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingPresetDraftComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun confirmedPresetDiscardsOpenDraftAndPreservesCurrentDns() {
        val group = RoutingGroup(
            "work", "Работа", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val original = RoutingConfig(groups = listOf(group), dnsProvider = DnsProvider.QUAD9)
        val config = mutableStateOf(original)
        val writes = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true), emptyList(), true, {},
                    {
                        writes += it
                        config.value = it
                    }, {},
                )
            }
        }
        val row = hasAnyAncestor(hasTestTag("android_routing_group_work"))
        compose.onNode(hasText("Редактировать") and row).performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextClearance()
        compose.onNodeWithText("Название группы").performTextInput("Несохранённое имя")
        compose.onNodeWithTag("routing_preset_full").performScrollTo().performClick()
        compose.onNodeWithTag("routing_preset_cancel").performClick()
        compose.onNodeWithTag("routing_group_editor").assertExists()
        compose.runOnIdle { assertEquals(emptyList<RoutingConfig>(), writes) }
        compose.onNodeWithTag("routing_preset_full").performScrollTo().performClick()
        compose.onNodeWithTag("routing_preset_confirm").performClick()
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(RoutingPresets.fullTunnel().copy(dnsProvider = DnsProvider.QUAD9)), writes)
            assertEquals(writes.single(), config.value)
        }
    }
}
