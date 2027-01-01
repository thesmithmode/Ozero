package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.TunnelController
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingRemovalRecoveryComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun failedRemovalPreservesUnsavedTextAndRetryRemovesOnlyTheEditedGroup() {
        val group = RoutingGroup(
            "work", "Исходная", true, RoutingGroupAction.Auto, RoutingGroupSources(domains = listOf("work.example")),
        )
        val other = group.copy(id = "keep", name = "Другая")
        val original = RoutingConfig(groups = listOf(group, other))
        val persisted = RoutingConfigCodec.toJson(original)
        val expected = original.copy(groups = listOf(other))
        val settings = SplitTunnelTestSettings().apply { emitRoutingJson(persisted) }
        val vm = compose.runOnUiThread {
            SplitTunnelViewModel(
                SplitTunnelTestApps(emptyList()), SplitTunnelTestRuleDao(), settings, TunnelController(),
            )
        }
        try {
            compose.setContent {
                val policy by vm.routingPolicy.collectAsState()
                OzeroTheme {
                    AndroidRoutingPolicyScreen(
                        policy, emptyList(), true, {}, vm::onRoutingConfigChange, vm::resetRoutingPolicy,
                    )
                }
            }
            val groupRow = hasAnyAncestor(hasTestTag("android_routing_group_work"))
            compose.onNode(hasText("Редактировать") and groupRow).performScrollTo().performClick()
            compose.onNodeWithText("Название группы").performScrollTo().performTextReplacement("Незаписанное имя")
            val remove = compose.onNode(hasText("Удалить") and groupRow)
            val first = CompletableDeferred<Unit>()
            compose.runOnIdle {
                settings.failRoutingWrite = true
                settings.routingGate = first
            }
            remove.performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(persisted, settings.routingJson)
                assertEquals(listOf(expected), settings.requestedConfigs())
                first.complete(Unit)
            }
            compose.onNode(hasSetTextAction() and hasText("Незаписанное имя")).performScrollTo().assertExists()
            compose.runOnIdle {
                assertEquals(persisted, settings.routingJson)
                assertEquals(original, vm.routingPolicy.value.config)
                settings.failRoutingWrite = false
                settings.routingGate = null
            }
            remove.performScrollTo().performClick()
            compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
            compose.onNodeWithTag("android_routing_group_work").assertDoesNotExist()
            compose.onNodeWithTag("android_routing_group_keep").assertExists()
            compose.runOnIdle {
                assertEquals(listOf(expected, expected), settings.requestedConfigs())
                assertEquals(expected, RoutingConfigCodec.fromJson(requireNotNull(settings.routingJson)))
            }
        } finally {
            compose.runOnIdle { vm.viewModelScope.cancel() }
        }
    }

    private fun SplitTunnelTestSettings.requestedConfigs() = routingWrites.map {
        RoutingConfigCodec.fromJson(requireNotNull(it))
    }
}
