package ru.ozero.app.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.shared.routing.RoutingDnsProviderSelector
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routing.RoutingGroupRow
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h1600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingEditorDefaultsComposeTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun dnsProviderSelectionRespectsEnabledState() {
        val selected = mutableStateOf(DnsProvider.ENGINE)
        val enabled = mutableStateOf(false)
        rule.setContent {
            MaterialTheme {
                RoutingDnsProviderSelector(selected.value, { selected.value = it }, enabled.value)
            }
        }
        rule.onNodeWithTag("routing_dns_provider_cloudflare").assertIsNotEnabled()
        rule.runOnIdle { enabled.value = true }
        rule.onNodeWithTag("routing_dns_provider_cloudflare").performClick().assertIsSelected()
        rule.runOnIdle { assertEquals(DnsProvider.CLOUDFLARE, selected.value) }
    }

    @Test
    fun unavailableGroupCannotBeEnabledButCanBeEdited() {
        var edits = 0
        rule.setContent {
            MaterialTheme {
                RoutingGroupRow(
                    name = "Group",
                    priority = "1",
                    summary = "Unavailable",
                    enabled = false,
                    canMoveUp = false,
                    canMoveDown = false,
                    editable = true,
                    canEnable = false,
                    onToggle = {},
                    onMove = {},
                    onEdit = { edits++ },
                    onRemove = {},
                    switchModifier = Modifier.testTag("group_switch"),
                )
            }
        }
        rule.onNodeWithTag("group_switch").assertIsNotEnabled()
        rule.onNodeWithText("Редактировать").performClick()
        rule.runOnIdle { assertEquals(1, edits) }
    }

    @Test
    fun editorReportsNoCatalogMatchesForSearch() {
        val group = RoutingGroup(
            "group", "Group", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        rule.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(
                        draft = RoutingGroupDraft(group),
                        availableEngineIds = emptyList(),
                        directAllowed = true,
                        onDraftChange = {},
                        onCancel = {},
                        onSave = {},
                    )
                }
            }
        }
        rule.onNodeWithText("Группа правил").assertExists()
        rule.onNodeWithTag("routing_catalog_search")
            .performScrollTo().performTextInput("no-such-catalog-entry-987654")
        rule.onNodeWithText("Других совпадений нет").performScrollTo().assertIsDisplayed()
    }
}
