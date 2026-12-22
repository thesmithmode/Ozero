package ru.ozero.app.ui.splittunnel

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig

class AndroidRoutingPolicyScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun dnsSelectionUpdatesPolicyAndDraftCancellationDoesNotChangeIt() {
        var policy by mutableStateOf(RoutingConfig())
        compose.setContent {
            MaterialTheme {
                AndroidRoutingPolicyScreen(
                    state = AndroidRoutingPolicyState(config = policy, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { policy = it },
                    onReset = {},
                )
            }
        }
        compose.onNodeWithTag("routing_dns_provider_quad9").performScrollTo().performClick()
        compose.onNodeWithTag("routing_dns_provider_quad9").assertIsSelected()
        compose.onNodeWithTag("android_routing_add").performScrollTo().performClick()
        compose.onNodeWithText("Отмена").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(DnsProvider.QUAD9, policy.dnsProvider)
            assertEquals(emptyList<Any>(), policy.groups)
        }
    }
}
