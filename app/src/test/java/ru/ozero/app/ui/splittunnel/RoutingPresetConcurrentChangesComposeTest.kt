package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingPolicyPresetLabels
import ru.ozero.shared.routing.RoutingPolicyPresets
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingPresetConcurrentChangesComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun changedGroupOrderAndSourcesRejectStalePresetAndAllowRetryAgainstCurrentPolicy() {
        fun group(id: String) = RoutingGroup(
            id, id, true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("$id.example")),
        )
        val first = group("first")
        val second = group("second")
        val third = group("third")
        val initial = RoutingConfig(groups = listOf(first, second, third))
        val config = mutableStateOf(initial)
        val attempts = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                RoutingPolicyPresets(
                    config = config.value,
                    enabled = true,
                    russiaEnabled = true,
                    rejectChanged = true,
                    labels = RoutingPolicyPresetLabels(
                        "Russia", "Full", "Replace?", "Regional rules", "Full tunnel", "Apply", "Cancel", "Changed",
                    ),
                    onApply = {
                        attempts += config.value
                        if (attempts.size == 1) "Save failed" else null
                    },
                )
            }
        }
        compose.onNodeWithTag("routing_preset_full").performClick()
        val external = initial.copy(
            groups = listOf(
                third.copy(enabled = false),
                first.copy(sources = RoutingGroupSources(domains = listOf("new.example"))),
            ),
        )
        compose.runOnIdle { config.value = external }
        compose.onNodeWithTag("routing_preset_confirm").performClick()
        compose.onNodeWithText("Changed").assertExists()
        compose.runOnIdle {
            assertEquals(emptyList<RoutingConfig>(), attempts)
            assertEquals(external, config.value)
        }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("routing_preset_full").performClick()
        compose.onNodeWithTag("routing_preset_confirm").performClick()
        compose.onNodeWithText("Save failed").assertExists()
        compose.runOnIdle { assertEquals(listOf(external), attempts) }
        compose.onNodeWithTag("routing_preset_confirm").performClick()
        compose.onNodeWithTag("routing_preset_dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(external, external), attempts)
            assertEquals(external, config.value)
        }
    }
}
