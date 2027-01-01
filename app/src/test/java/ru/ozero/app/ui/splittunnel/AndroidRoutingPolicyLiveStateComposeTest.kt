package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
class AndroidRoutingPolicyLiveStateComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun togglingGroupUsesLatestConfigAfterExternalUpdate() {
        val group = RoutingGroup(
            "work", "Работа", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val state = mutableStateOf(
            AndroidRoutingPolicyState(config = RoutingConfig(groups = listOf(group)), loaded = true),
        )
        val writes = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value, apps = emptyList(), editable = true,
                    onBack = {}, onChange = { writes += it }, onReset = {},
                )
            }
        }
        val updated = RoutingConfig(
            groups = listOf(group.copy(name = "Обновлено")), dnsProvider = DnsProvider.GOOGLE,
        )
        compose.runOnIdle { state.value = state.value.copy(config = updated) }
        compose.onNodeWithTag("android_routing_switch_work").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(updated.copy(groups = listOf(updated.groups.single().copy(enabled = false)))), writes)
        }
    }
}
