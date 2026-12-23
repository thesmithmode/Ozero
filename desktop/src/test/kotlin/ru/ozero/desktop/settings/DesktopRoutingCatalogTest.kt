package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

@OptIn(ExperimentalTestApi::class)
class DesktopRoutingCatalogTest {
    @Test
    fun `unavailable engine can be replaced while matching and DNS modes remain editable`() = runComposeUiTest {
        val group = RoutingGroup(
            id = "work",
            name = "Работа",
            enabled = true,
            action = RoutingGroupAction.engine("missing"),
            sources = RoutingGroupSources(domains = listOf("example.org")),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(draft.value, emptyList(), false, { draft.value = it }, {}, {})
                }
            }
        }
        onNodeWithText("Выбранный движок недоступен. Выберите доступное действие.").performScrollTo()
        onNodeWithText("Движок missing").assertIsNotEnabled()
        onNodeWithText("Блокировать").performScrollTo().performClick()
        onNodeWithText("Все типы условий").performScrollTo().performClick().assertIsSelected()
        onNodeWithTag("routing_dns_mode_tunnel").performScrollTo().performClick().assertIsSelected()
        assertEquals(RoutingGroupAction.Block.kind, draft.value.actionKind)
        assertEquals(RoutingDnsMode.TUNNEL, draft.value.dnsMode)
        assertEquals(true, draft.value.matchAll)
    }

    @Test
    fun `unknown selected entries remain removable after an empty search`() = runComposeUiTest {
        val group = RoutingGroup(
            id = "work",
            name = "Работа",
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(ruleSets = listOf("geosite:telegram")),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group).copy(ruleSets = setOf("geosite:telegram", "old:list")))
        setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(draft.value, emptyList(), true, { draft.value = it }, {}, {})
                }
            }
        }
        val search = onNodeWithTag("routing_catalog_search")
        search.performScrollTo().performTextReplacement("no-such-catalog-entry")
        onNodeWithText("Других совпадений нет").assertExists()
        onNodeWithText("old:list").assertExists()
        onNodeWithTag("routing_catalog_old:list").performScrollTo().assertIsOn().performClick()
        onNodeWithTag("routing_catalog_old:list").assertDoesNotExist()
        search.performScrollTo().performTextReplacement("Google")
        onNodeWithTag("routing_catalog_geosite:google").performScrollTo().performClick().assertIsOn()
        search.performScrollTo().performTextReplacement("no-such-catalog-entry")
        onNodeWithTag("routing_catalog_geosite:google").performScrollTo().assertIsOn().performClick()
        onNodeWithTag("routing_catalog_geosite:google").assertDoesNotExist()
        assertEquals(listOf("geosite:telegram"), draft.value.toGroup().sources.ruleSets)
    }

    @Test
    fun `selected lists can be removed while catalog search shows other results`() = runComposeUiTest {
        val group = RoutingGroup(
            id = "work",
            name = "Работа",
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(
                ruleSets = listOf("geosite:telegram", "geoip:telegram"),
                remoteRuleSets = listOf(RemoteRuleSet("work-list", "https://example.org/work.srs", RuleSetKind.DOMAIN)),
            ),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(draft.value, emptyList(), true, { draft.value = it }, {}, {})
                }
            }
        }
        onNodeWithTag("routing_catalog_search").performScrollTo().performTextInput("Google")
        onNodeWithTag("routing_catalog_geosite:telegram")
            .performScrollTo().assertIsOn().performClick().assertDoesNotExist()
        onNodeWithTag("routing_catalog_geoip:telegram")
            .performScrollTo().assertIsOn().performClick().assertDoesNotExist()
        onNodeWithTag("routing_remote_list_work-list").performScrollTo().assertIsOn().performClick().assertIsOff()
        assertEquals(emptySet<String>(), draft.value.ruleSets)
        assertEquals(emptySet<String>(), draft.value.remoteRuleSetIds)
        assertEquals(1, draft.value.remoteRuleSets.size)
    }
}
