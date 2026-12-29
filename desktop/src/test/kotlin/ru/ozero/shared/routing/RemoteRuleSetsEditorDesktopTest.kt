package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

@OptIn(ExperimentalTestApi::class)
internal class RemoteRuleSetsEditorDesktopTest {
    @Test
    fun `remote list form validates edits selection and removal`() = runComposeUiTest {
        var draft by mutableStateOf(
            RoutingGroupDraft(
                RoutingGroup(
                    "group", "Group", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
        )
        var form by mutableStateOf<RemoteRuleSetForm?>(null)
        setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RemoteRuleSetsEditor(draft, form, "ru", { form = it }, { draft = it })
                }
            }
        }
        onNodeWithText("Добавить HTTPS список").performScrollTo().performClick()
        onNodeWithText("Применить список").performScrollTo().performClick()
        onNodeWithText("ID должен содержать до 128 букв латиницы, цифр, точек, дефисов или подчёркиваний.")
            .performScrollTo().assertExists()
        onNode(hasSetTextAction() and hasText("ID списка")).performScrollTo().performTextReplacement("custom")
        onNode(hasSetTextAction() and hasText("HTTPS URL")).performScrollTo()
            .performTextReplacement("http://example.org/a.srs")
        onNodeWithText("Применить список").performScrollTo().performClick()
        onNodeWithText("Укажите HTTPS URL без учётных данных и фрагмента.").performScrollTo().assertExists()
        onNode(hasSetTextAction() and hasText("HTTPS URL")).performScrollTo()
            .performTextReplacement("https://example.org/a.srs")
        onNodeWithText("IP-подсети").performScrollTo().performClick()
        onNodeWithText("Применить список").performScrollTo().performClick()
        onNodeWithTag("routing_remote_list_custom").performScrollTo().assertIsOn().performClick().assertIsOff()
        onNodeWithText("Редактировать").performScrollTo().performClick()
        onNode(hasSetTextAction() and hasText("ID списка")).performScrollTo().performTextReplacement("renamed")
        onNodeWithText("Применить список").performScrollTo().performClick()
        onNodeWithTag("routing_remote_list_renamed").performScrollTo().assertIsOff().performClick().assertIsOn()
        runOnIdle {
            assertEquals(RuleSetKind.IP, draft.remoteRuleSets.single().kind)
            assertEquals(setOf("renamed"), draft.remoteRuleSetIds)
        }
        onNodeWithText("Удалить").performScrollTo().performClick()
        runOnIdle {
            assertTrue(draft.remoteRuleSets.isEmpty())
            assertTrue(draft.remoteRuleSetIds.isEmpty())
            assertEquals("example.org", draft.domains)
        }
    }

    @Test
    fun `group editor passes selected language to remote list form and validation`() = runComposeUiTest {
        var draft by mutableStateOf(
            RoutingGroupDraft(
                RoutingGroup(
                    "group", "Group", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
        )
        setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(
                        draft = draft,
                        availableEngineIds = emptyList(),
                        directAllowed = true,
                        onDraftChange = { draft = it },
                        onCancel = {},
                        onSave = {},
                        languageTag = "en",
                    )
                }
            }
        }
        onNodeWithText("Custom rule sets").performScrollTo().assertExists()
        onNodeWithText("Add HTTPS list").performScrollTo().performClick()
        onNodeWithText("IP subnets").performScrollTo().assertExists()
        onNodeWithText("Apply list").performScrollTo().performClick()
        onNodeWithText("ID must contain at most 128 Latin letters, digits, dots, hyphens or underscores.")
            .performScrollTo().assertExists()
    }
}
