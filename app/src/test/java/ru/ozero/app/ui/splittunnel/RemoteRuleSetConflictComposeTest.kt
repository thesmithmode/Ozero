package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RemoteRuleSetConflictComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun duplicateRemoteIdKeepsExistingRuleUntilCorrectedAndSaved() {
        val existing = RemoteRuleSet("work", "https://example.org/work.srs", RuleSetKind.DOMAIN)
        val group = RoutingGroup(
            "group", "Work", true, RoutingGroupAction.Auto,
            RoutingGroupSources(remoteRuleSets = listOf(existing)),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        val changes = mutableListOf<RoutingGroupDraft>()
        var saved: RoutingGroup? = null
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(
                        draft = draft.value,
                        availableEngineIds = emptyList(),
                        directAllowed = true,
                        onDraftChange = {
                            changes += it
                            draft.value = it
                        },
                        onCancel = {},
                        onSave = { saved = draft.value.toGroup() },
                    )
                }
            }
        }
        compose.onNodeWithText("Добавить HTTPS список").performScrollTo().performClick()
        compose.onNodeWithText("ID списка").performScrollTo().performTextInput("work")
        compose.onNodeWithText("HTTPS URL").performScrollTo().performTextInput("https://example.org/new.srs")
        compose.onNodeWithText("Применить список").performScrollTo().performClick()
        compose.onNodeWithText("Список с таким ID уже существует.").performScrollTo().assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(emptyList<RoutingGroupDraft>(), changes)
            assertEquals(listOf(existing), draft.value.remoteRuleSets)
            assertNull(saved)
        }
        compose.onNodeWithText("ID списка").performScrollTo().performTextReplacement("new")
        compose.onNodeWithText("IP-подсети").performScrollTo().performClick()
        compose.onNodeWithText("Применить список").performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            val added = RemoteRuleSet("new", "https://example.org/new.srs", RuleSetKind.IP)
            assertEquals(1, changes.size)
            assertEquals(listOf(existing, added), saved?.sources?.remoteRuleSets)
            assertEquals(listOf(existing), group.sources.remoteRuleSets)
        }
    }
}
