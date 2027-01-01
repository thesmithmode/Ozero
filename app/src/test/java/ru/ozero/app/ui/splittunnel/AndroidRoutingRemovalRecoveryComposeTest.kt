package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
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
import ru.ozero.shared.routingui.DnsProvider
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

    @Test
    fun newerRestoredPolicyKeepsSubmittedDraftEditableWithoutUndoingUnrelatedRules() {
        val edit = openSubmittedDraft("Черновик")
        val restored = edit.original.copy(dnsProvider = DnsProvider.GOOGLE)
        compose.runOnIdle { edit.finish(restored) }
        compose.onNode(hasSetTextAction() and hasText("Черновик")).assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            val updated = edit.group.copy(name = "Черновик")
            assertEquals(listOf(edit.original, restored).map { it.copy(groups = listOf(updated)) }, edit.writes)
            edit.finish(edit.writes.last())
        }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
    }

    @Test
    fun delayedConfirmationAfterANewEditDoesNotCloseOrOverwriteTheNewDraft() {
        val edit = openSubmittedDraft("Первая")
        compose.runOnIdle { edit.finish(edit.original) }
        compose.onNode(hasSetTextAction() and hasText("Первая")).performTextReplacement("Вторая")
        compose.runOnIdle { edit.state.value = edit.state.value.copy(config = edit.writes.single()) }
        compose.onNode(hasSetTextAction() and hasText("Вторая")).assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("Первая", "Вторая"), edit.writes.map { it.groups.single().name })
            edit.finish(edit.writes.last())
        }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
    }

    @Test
    fun retainedDraftDoesNotOverwriteTheSameGroupChangedByRestore() {
        val edit = openSubmittedDraft("Черновик")
        val restored = edit.original.copy(groups = listOf(edit.group.copy(name = "Из архива")))
        compose.runOnIdle { edit.finish(restored) }
        compose.onNodeWithText("Сохранить").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("Группа была изменена. Откройте её заново.").assertExists()
        compose.onNode(hasSetTextAction() and hasText("Черновик")).assertExists()
        compose.runOnIdle {
            assertEquals(1, edit.writes.size)
            assertEquals(restored, edit.state.value.config)
        }
    }

    @Test
    fun latestObservedRestoreAfterStorageFailureCannotFreezeOrCloseTheFailedDraft() {
        val edit = openSubmittedDraft("Черновик")
        val restored = edit.original.copy(dnsProvider = DnsProvider.QUAD9)
        val failure = "Не удалось сохранить правила."
        compose.runOnIdle { edit.finish(restored, failure) }
        compose.onNode(hasSetTextAction() and hasText("Черновик")).assertExists()
        compose.onNodeWithText(failure).assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(2, edit.writes.size)
            assertEquals(DnsProvider.QUAD9, edit.writes.last().dnsProvider)
        }
    }

    @Test
    fun failureOfALaterDnsChoiceIsNotClaimedByAnEarlierGroupDraft() {
        val edit = openSubmittedDraft("Черновик")
        val restored = edit.original.copy(privateDirect = false)
        compose.runOnIdle { edit.finish(restored) }
        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick()
        val failure = "Не удалось сохранить правила."
        compose.runOnIdle {
            assertEquals(2, edit.writes.size)
            assertEquals(DnsProvider.GOOGLE, edit.writes.last().dnsProvider)
            edit.finish(restored, failure)
            edit.state.value = edit.state.value.copy(error = failure)
        }
        val editor = hasAnyAncestor(hasTestTag("routing_group_editor"))
        compose.onNode(hasText(failure) and editor).assertDoesNotExist()
        compose.onNodeWithText(failure).assertExists()
        compose.onNode(hasSetTextAction() and hasText("Черновик")).assertExists()
        compose.runOnIdle {
            edit.state.value = edit.state.value.copy(config = edit.writes.first(), error = null)
        }
        compose.onNode(hasSetTextAction() and hasText("Черновик")).assertExists()
    }

    private fun openSubmittedDraft(name: String): PendingGroupEdit {
        val edit = PendingGroupEdit()
        compose.setContent {
            OzeroTheme { AndroidRoutingPolicyScreen(edit.state.value, emptyList(), true, {}, edit::submit, {}) }
        }
        val row = hasAnyAncestor(hasTestTag("android_routing_group_work"))
        compose.onNode(hasText("Редактировать") and row).performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Исходная")).performTextReplacement(name)
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(true, edit.state.value.saving) }
        return edit
    }

    private class PendingGroupEdit {
        val group = RoutingGroup(
            "work", "Исходная", true, RoutingGroupAction.Auto, RoutingGroupSources(domains = listOf("work.example")),
        )
        val original = RoutingConfig(groups = listOf(group))
        val state = mutableStateOf(AndroidRoutingPolicyState(config = original, loaded = true))
        val writes = mutableListOf<RoutingConfig>()

        fun submit(config: RoutingConfig) {
            writes += config
            state.value = state.value.copy(saving = true, writeAttempt = state.value.writeAttempt + 1)
        }

        fun finish(observed: RoutingConfig, failure: String? = null) {
            val receipt = AndroidRoutingWriteResult(state.value.writeAttempt, failure)
            state.value = state.value.copy(config = observed, saving = false, error = null, lastWrite = receipt)
        }
    }

    private fun SplitTunnelTestSettings.requestedConfigs() = routingWrites.map {
        RoutingConfigCodec.fromJson(requireNotNull(it))
    }
}
