package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingPolicyDraftState
import ru.ozero.shared.routing.RoutingPolicyGroupLabels
import ru.ozero.shared.routing.RoutingPolicyGroupOptions
import ru.ozero.shared.routing.RoutingPolicyGroups
import ru.ozero.shared.routing.defaultRoutingActionLabel
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingModelRules

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingPolicyGroupsBoundaryComposeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun emptyListLimitRemovalAndCancelUpdateTheEditor() {
        val config = mutableStateOf(RoutingConfig())
        val editor = RoutingPolicyDraftState()
        var saves = 0
        val options = RoutingPolicyGroupOptions(
            engines = emptyList(), directAllowed = true, languageTag = "ru",
            labels = RoutingPolicyGroupLabels("Groups", "Add", { "$it" }, { "" }, ::defaultRoutingActionLabel),
            canEnable = { true }, groupTag = { "group_$it" }, switchTag = { "switch_$it" }, addTag = "add",
        )
        val group = RoutingGroup(
            "work", "Work", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingPolicyGroups(
                        config = config.value, enabled = true, editor = editor, options = options,
                        nameFieldModifier = Modifier.testTag("name"),
                        onToggle = { _, _ -> }, onMove = { _, _ -> },
                        onRemove = { removed ->
                            config.value = config.value.copy(
                                groups = config.value.groups.filterNot { it.id == removed.id },
                            )
                            true
                        },
                        onSave = { _, _ -> saves++ }, platformFields = { _, _ -> },
                    )
                }
            }
        }
        compose.onNodeWithText("Groups").assertExists()
        compose.onNodeWithTag("add").assertIsEnabled().performClick()
        compose.onNodeWithTag("name").performScrollTo().assertExists()
        compose.onNodeWithText("Отмена").performScrollTo().performClick()
        compose.onNodeWithTag("name").assertDoesNotExist()
        compose.runOnIdle {
            assertNull(editor.draft)
            assertEquals(0, saves)
            config.value = RoutingConfig(
                groups = List(RoutingModelRules.MAX_GROUPS) { index -> group.copy(id = "g$index") },
            )
        }
        compose.onNodeWithTag("add").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { config.value = RoutingConfig(groups = listOf(group)) }
        compose.onNodeWithText("Редактировать").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(group, editor.draft?.original) }
        compose.onNodeWithText("Удалить").performScrollTo().performClick()
        compose.onNodeWithTag("name").assertDoesNotExist()
        compose.onNodeWithTag("add").performScrollTo().assertIsEnabled()
        compose.runOnIdle {
            assertNull(editor.draft)
            assertTrue(config.value.groups.isEmpty())
            assertEquals(0, saves)
        }
    }

    @Test
    fun removingAnotherGroupKeepsTheOpenDraftUntilItsOwnGroupIsRemoved() {
        val first = RoutingGroup(
            "first", "First", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val second = first.copy(id = "second", name = "Second")
        val config = mutableStateOf(RoutingConfig(groups = listOf(first, second)))
        val editor = RoutingPolicyDraftState()
        val removed = mutableListOf<String>()
        val options = RoutingPolicyGroupOptions(
            engines = emptyList(), directAllowed = true, languageTag = "ru",
            labels = RoutingPolicyGroupLabels("Groups", "Add", { "$it" }, { "" }, ::defaultRoutingActionLabel),
            canEnable = { true }, groupTag = { "group_$it" }, switchTag = { "switch_$it" }, addTag = "add",
        )
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingPolicyGroups(
                        config = config.value, enabled = true, editor = editor, options = options,
                        nameFieldModifier = Modifier.testTag("name"),
                        onToggle = { _, _ -> }, onMove = { _, _ -> },
                        onRemove = { group ->
                            removed.add(group.id)
                            config.value = config.value.copy(
                                groups = config.value.groups.filterNot { it.id == group.id },
                            )
                            true
                        },
                        onSave = { _, _ -> }, platformFields = { _, _ -> },
                    )
                }
            }
        }
        compose.onAllNodesWithText("Редактировать")[0].performScrollTo().performClick()
        compose.onAllNodesWithText("Удалить")[1].performScrollTo().performClick()
        compose.onNodeWithTag("name").performScrollTo().assertExists()
        compose.runOnIdle {
            assertEquals(listOf("second"), removed)
            assertEquals(first, editor.draft?.original)
            assertEquals(listOf(first), config.value.groups)
        }
        compose.onNodeWithText("Удалить").performScrollTo().performClick()
        compose.onNodeWithTag("name").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("second", "first"), removed)
            assertNull(editor.draft)
            assertTrue(config.value.groups.isEmpty())
        }
    }

    @Test
    fun cancelEditingOneGroupAndOpenAnotherKeepsSavedGroupsUnchanged() {
        val first = RoutingGroup(
            "first", "First", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("first.example")),
        )
        val second = first.copy(id = "second", name = "Second")
        val config = RoutingConfig(groups = listOf(first, second))
        val editor = RoutingPolicyDraftState()
        var saves = 0
        val options = RoutingPolicyGroupOptions(
            engines = emptyList(), directAllowed = true, languageTag = "ru",
            labels = RoutingPolicyGroupLabels("Groups", "Add", { "$it" }, { "" }, ::defaultRoutingActionLabel),
            canEnable = { true }, groupTag = { "group_$it" }, switchTag = { "switch_$it" }, addTag = "add",
        )
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingPolicyGroups(
                        config = config, enabled = true, editor = editor, options = options,
                        nameFieldModifier = Modifier.testTag("name"),
                        onToggle = { _, _ -> }, onMove = { _, _ -> }, onRemove = { false },
                        onSave = { _, _ -> saves++ }, platformFields = { _, _ -> },
                    )
                }
            }
        }
        compose.onAllNodesWithText("Редактировать")[0].performScrollTo().performClick()
        compose.onNodeWithTag("name").performScrollTo().performTextClearance()
        compose.onNodeWithTag("name").performTextInput("Unsaved")
        compose.runOnIdle { assertEquals("Unsaved", editor.draft?.name) }
        compose.onNodeWithText("Отмена").performScrollTo().performClick()
        compose.onAllNodesWithText("Редактировать")[1].performScrollTo().performClick()
        compose.runOnIdle { assertEquals(second, editor.draft?.original) }
        compose.onNodeWithText("Отмена").performScrollTo().performClick()
        compose.onAllNodesWithText("Редактировать")[0].performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(first, editor.draft?.original)
            assertEquals("First", editor.draft?.name)
            assertEquals(listOf(first, second), config.groups)
            assertEquals(0, saves)
        }
    }

}
