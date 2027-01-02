package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingDraftAvailabilityComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unsentDraftSurvivesUnavailablePolicyAndEditingLockBeforeSave() {
        val group = RoutingGroup(
            "work", "Работа", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val original = RoutingConfig(groups = listOf(group), dnsProvider = DnsProvider.QUAD9)
        val state = mutableStateOf(AndroidRoutingPolicyState(config = original, loaded = true))
        val editable = mutableStateOf(true)
        val writes = mutableListOf<RoutingConfig>()
        var resets = 0
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value, emptyList(), editable.value, {}, { writes += it }, { resets++ },
                )
            }
        }
        val workRow = hasAnyAncestor(hasTestTag("android_routing_group_work"))
        compose.onNode(hasText("Редактировать") and workRow)
            .performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextClearance()
        compose.onNodeWithText("Название группы").performTextInput("Новый черновик")
        compose.runOnIdle {
            state.value = AndroidRoutingPolicyState(
                config = null, loaded = true, error = "Чтение недоступно",
            )
        }
        compose.onNodeWithText("Чтение недоступно").assertExists()
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, resets)
            assertEquals(emptyList<RoutingConfig>(), writes)
            state.value = AndroidRoutingPolicyState(config = original, loaded = true)
            editable.value = false
        }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.onNodeWithTag("android_routing_add").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { editable.value = true }
        compose.onNodeWithText("Новый черновик").performScrollTo().assertExists()
        compose.runOnIdle { state.value = state.value.copy(saving = true) }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.onNodeWithTag("android_routing_switch_work").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(saving = false) }
        compose.onNodeWithText("Новый черновик").performScrollTo().assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        val expected = original.copy(groups = listOf(group.copy(name = "Новый черновик")))
        compose.runOnIdle {
            assertEquals(listOf(expected), writes)
            state.value = state.value.copy(saving = true, writeAttempt = 1)
        }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(saving = false, error = "Ошибка записи") }
        compose.onNodeWithText("Новый черновик").performScrollTo().assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(expected, expected), writes)
            assertEquals(0, resets)
            state.value = AndroidRoutingPolicyState(config = expected, loaded = true, writeAttempt = 2)
        }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
    }
}
