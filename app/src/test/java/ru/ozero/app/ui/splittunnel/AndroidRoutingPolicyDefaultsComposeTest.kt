package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
class AndroidRoutingPolicyDefaultsComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun defaultActionDnsAndLocalNetworkCanChangeIndependently() {
        val group = RoutingGroup(
            "work", "Работа", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val original = RoutingConfig(groups = listOf(group), privateDirect = false)
        val config = mutableStateOf(original)
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(), editable = true, onBack = {},
                    onChange = { config.value = it }, onReset = {},
                )
            }
        }
        compose.onNodeWithText("Напрямую").performScrollTo().performClick()
        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick()
        compose.onNode(isToggleable() and hasAnyAncestor(hasTestTag("android_routing_group_work")))
            .assertIsOn()
        compose.onNodeWithText("Прямой доступ к локальным сетям").performScrollTo()
        compose.onNode(isToggleable() and hasAnySibling(hasText("Прямой доступ к локальным сетям")))
            .performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.runOnIdle {
            assertEquals(
                original.copy(
                    finalAction = RoutingGroupAction.Direct,
                    dnsProvider = DnsProvider.GOOGLE,
                    privateDirect = true,
                ),
                config.value,
            )
        }
    }
}
