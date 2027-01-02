package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
class AndroidRoutingGroupRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun groupChangesPreserveNeighborsAndDns() {
        val first = RoutingGroup(
            "first", "Первая", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("first.example")),
        )
        val middle = first.copy(id = "middle", name = "Средняя", action = RoutingGroupAction.Block)
        val last = first.copy(id = "last", name = "Последняя")
        val initial = RoutingConfig(groups = listOf(first, middle, last), dnsProvider = DnsProvider.QUAD9)
        val config = mutableStateOf(initial)
        val writes = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true), emptyList(), true, {},
                    {
                        writes += it
                        config.value = it
                    },
                    {},
                )
            }
        }
        val middleRow = hasAnyAncestor(hasTestTag("android_routing_group_middle"))
        compose.onNode(hasContentDescription("Повысить приоритет") and middleRow).performScrollTo().performClick()
        val reordered = initial.copy(groups = listOf(middle, first, last))
        compose.runOnIdle { assertEquals(listOf(reordered), writes) }
        compose.onNodeWithTag("android_routing_switch_first").performScrollTo().performClick()
        val disabled = reordered.copy(groups = listOf(middle, first.copy(enabled = false), last))
        compose.runOnIdle { assertEquals(listOf(reordered, disabled), writes) }
        compose.onNode(hasText("Удалить") and middleRow).performScrollTo().performClick()
        val removed = disabled.copy(groups = listOf(first.copy(enabled = false), last))
        compose.runOnIdle {
            assertEquals(listOf(reordered, disabled, removed), writes)
            assertEquals(removed, config.value)
        }
    }
}
