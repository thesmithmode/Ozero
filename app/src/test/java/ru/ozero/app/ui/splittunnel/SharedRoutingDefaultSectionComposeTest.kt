package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnySibling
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
import ru.ozero.shared.routing.RoutingPolicyDefaultLabels
import ru.ozero.shared.routing.RoutingPolicyDefaultSection
import ru.ozero.shared.routing.defaultRoutingActionLabel
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingDefaultSectionComposeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun labelsAndDefaultControlsFollowStateAndUserChanges() {
        val config = mutableStateOf(RoutingConfig(privateDirect = false))
        val labels = mutableStateOf(RoutingPolicyDefaultLabels("Defaults", "Private networks"))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingPolicyDefaultSection(
                        config = config.value,
                        engines = emptyList(),
                        directAllowed = true,
                        actionLabel = ::defaultRoutingActionLabel,
                        labels = labels.value,
                        onFinalAction = { config.value = config.value.copy(finalAction = it) },
                        onDnsProvider = { config.value = config.value.copy(dnsProvider = it) },
                        onPrivateDirect = { config.value = config.value.copy(privateDirect = it) },
                    )
                }
            }
        }
        compose.onNodeWithText("Defaults").assertExists()
        compose.onNodeWithText("Current: Текущий движок").assertDoesNotExist()
        compose.onNodeWithText("Текущий движок").assertIsSelected()
        compose.runOnIdle {
            labels.value = RoutingPolicyDefaultLabels("Updated defaults", "Local networks", "Current")
            config.value = config.value.copy(finalAction = RoutingGroupAction.Block)
        }
        compose.onNodeWithText("Defaults").assertDoesNotExist()
        compose.onNodeWithText("Updated defaults").assertExists()
        compose.onNodeWithText("Current: Блокировать").assertExists()
        compose.onNodeWithText("Напрямую").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("Current: Напрямую").assertExists()
        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick().assertIsSelected()
        compose.onNode(isToggleable() and hasAnySibling(hasText("Local networks")))
            .performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.runOnIdle {
            assertEquals(RoutingGroupAction.Direct, config.value.finalAction)
            assertEquals(DnsProvider.GOOGLE, config.value.dnsProvider)
            assertEquals(true, config.value.privateDirect)
        }
    }
}
