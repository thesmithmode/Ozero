package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingDraftFeedback
import ru.ozero.shared.routing.RoutingPolicyDraftState
import ru.ozero.shared.routing.RoutingPolicyGroupLabels
import ru.ozero.shared.routing.RoutingPolicyGroupOptions
import ru.ozero.shared.routing.RoutingPolicyGroups
import ru.ozero.shared.routing.defaultRoutingActionLabel
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingPolicyGroupsComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun failedRemovalKeepsEditedRouteAndHiddenListStillAllowsSavingIt() {
        val group = RoutingGroup(
            "work", "Work", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val editor = RoutingPolicyDraftState()
        val showGroups = mutableStateOf(true)
        var removed: RoutingGroup? = null
        var opened: RoutingGroup? = null
        var saved: RoutingGroupDraft? = null
        var creating = true
        val options = RoutingPolicyGroupOptions(
            engines = emptyList(),
            directAllowed = true,
            languageTag = "ru",
            labels = RoutingPolicyGroupLabels("Groups", "Add", { "$it" }, { "" }, ::defaultRoutingActionLabel),
            canEnable = { true },
            groupTag = { "group_$it" },
            switchTag = { "switch_$it" },
            addTag = "add",
            errorText = { "Save failed: $it" },
        )
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingPolicyGroups(
                        config = RoutingConfig(groups = listOf(group)),
                        enabled = true,
                        editor = editor,
                        options = options,
                        nameFieldModifier = Modifier.testTag("name"),
                        showGroups = showGroups.value,
                        onOpen = { opened = it },
                        onToggle = { _, _ -> },
                        onMove = { _, _ -> },
                        onRemove = {
                            removed = it
                            false
                        },
                        onSave = { draft, isCreating ->
                            saved = draft
                            creating = isCreating
                        },
                        platformFields = { _, _ -> },
                    )
                }
            }
        }
        compose.onNodeWithText("Редактировать").performScrollTo().performClick()
        compose.onNodeWithTag("name").performScrollTo().performTextClearance()
        compose.onNodeWithTag("name").performTextInput("Draft")
        compose.onNodeWithText("Удалить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(group, opened)
            assertEquals(group, removed)
            assertEquals("Draft", editor.draft?.name)
            editor.fail(RoutingDraftFeedback.Message("storage"))
            showGroups.value = false
        }
        compose.onNodeWithTag("group_work").assertDoesNotExist()
        compose.onNodeWithTag("add").assertDoesNotExist()
        compose.onNodeWithText("Save failed: storage").performScrollTo().assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertFalse(creating)
            assertEquals(group.copy(name = "Draft"), saved?.toGroup())
        }
    }
}
