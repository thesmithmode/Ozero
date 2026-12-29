package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingPolicyEditorContent
import ru.ozero.shared.routingui.RoutingPolicyEditorLabels
import ru.ozero.shared.routingui.RoutingPolicyEditorTags
import ru.ozero.shared.routingui.RoutingPolicyModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingImportStateComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun importOfCurrentRulesDiscardsUncommittedEditorWithoutWritingAndChangedImportWaitsForStorage() {
        val group = RoutingGroup(
            "work", "Work", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("work.example")),
        )
        val original = RoutingConfig(groups = listOf(group))
        val state = mutableStateOf(AndroidRoutingPolicyState(config = original, loaded = true))
        val writes = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state = state.value,
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { writes.add(it) },
                    onReset = {},
                )
            }
        }
        compose.onNodeWithText("Редактировать").performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextReplacement("Draft")
        compose.onNodeWithText("Редактировать").performScrollTo().performClick()
        compose.onNodeWithText("Draft").assertExists()
        confirmImport(original)
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<RoutingConfig>(), writes) }

        val next = original.copy(dnsProvider = DnsProvider.QUAD9)
        confirmImport(next)
        compose.onNodeWithTag("android_routing_add").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf(next), writes)
            state.value = state.value.copy(config = next, writeAttempt = 1)
        }
        compose.onNodeWithTag("android_routing_add").assertIsEnabled()
        compose.onNodeWithText("Удалить").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(next, next.copy(groups = emptyList())), writes) }
    }

    private fun confirmImport(config: RoutingConfig) {
        compose.onNodeWithText("Импорт").performScrollTo().performClick()
        compose.onNodeWithText("Вставьте JSON правил").performScrollTo()
            .performTextReplacement(RoutingConfigCodec.toJson(config))
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
    }

    @Test
    fun sharedImportPreservesTypedJsonAndLocksSubmissionWhenEditingBecomesUnavailable() {
        val editable = mutableStateOf(true)
        val payloads = mutableListOf<String>()
        val policy = RoutingPolicyModel()
        val labels = RoutingPolicyEditorLabels(title = "Policy import")
        compose.setContent {
            OzeroTheme {
                RoutingPolicyEditorContent(
                    policy = policy,
                    engineOptions = emptyList(),
                    labels = labels,
                    editable = editable.value,
                    onPolicyChange = { error("Import should be validated before changing a policy") },
                    onImportJson = { payloads.add(it) },
                    onExport = {},
                    modifier = Modifier.testTag("policy-container"),
                )
            }
        }
        compose.onNodeWithText("Policy import").assertExists()
        compose.onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
        val input = compose.onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON)
        val apply = compose.onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT)
        val json = """{"rules":[]}"""
        input.performTextReplacement(json)
        apply.assertIsEnabled()
        compose.runOnIdle { editable.value = false }
        input.assertIsNotEnabled().assertTextContains(json)
        apply.assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(emptyList<String>(), payloads)
            editable.value = true
        }
        apply.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(json), payloads) }
    }
}
