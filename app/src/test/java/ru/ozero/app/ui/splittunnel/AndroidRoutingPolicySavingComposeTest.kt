package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingPolicySavingComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun savingLocksPolicyChangesButAllowsBackAndRestoresControlsAfterward() {
        val group = RoutingGroup(
            "work", "Работа", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val original = RoutingConfig(groups = listOf(group), dnsProvider = DnsProvider.QUAD9)
        val state = mutableStateOf(AndroidRoutingPolicyState(config = original, loaded = true, saving = true))
        val writes = mutableListOf<RoutingConfig>()
        var backs = 0
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value, apps = emptyList(), editable = true,
                    onBack = { backs++ }, onChange = { writes += it }, onReset = {},
                )
            }
        }

        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("routing_preset_russia").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("android_routing_switch_work").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("android_routing_add").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.runOnIdle {
            assertEquals(1, backs)
            assertEquals(emptyList<RoutingConfig>(), writes)
            state.value = state.value.copy(saving = false)
        }
        compose.onNodeWithTag("android_routing_add").assertIsEnabled()
        compose.onNodeWithTag("android_routing_switch_work").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("routing_preset_russia").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(original.copy(dnsProvider = DnsProvider.GOOGLE)), writes) }
    }
}
