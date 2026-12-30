package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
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
import ru.ozero.shared.routingui.RoutingGroupAction

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingDefaultsComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun defaultsUpdateIndependentlyAndLockWhileSaving() {
        val initial = RoutingConfig()
        val config = mutableStateOf(initial)
        val saving = mutableStateOf(false)
        var writes = 0
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true, saving = saving.value),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = {
                        config.value = it
                        writes++
                    },
                    onReset = {},
                )
            }
        }

        compose.onNodeWithText("Блокировать").performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(initial.copy(finalAction = RoutingGroupAction.Block), config.value) }
        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle {
            assertEquals(
                initial.copy(finalAction = RoutingGroupAction.Block, dnsProvider = DnsProvider.GOOGLE),
                config.value,
            )
        }
        compose.onNode(isToggleable()).performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.runOnIdle {
            assertEquals(
                initial.copy(
                    finalAction = RoutingGroupAction.Block,
                    dnsProvider = DnsProvider.GOOGLE,
                    privateDirect = false,
                ),
                config.value,
            )
            assertEquals(3, writes)
            saving.value = true
        }
        compose.onNodeWithText("Напрямую").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("routing_dns_provider_engine").performScrollTo().assertIsNotEnabled()
        compose.onNode(isToggleable()).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(3, writes) }
    }
}
