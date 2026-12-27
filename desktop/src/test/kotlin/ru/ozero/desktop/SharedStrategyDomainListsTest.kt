package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.strategy.DomainList
import ru.ozero.app.ui.strategy.SharedStrategyDomainListsSheet
import ru.ozero.app.ui.strategy.StrategyDomainListLabels

@OptIn(ExperimentalTestApi::class)
class SharedStrategyDomainListsTest {
    @Test
    fun `invalid drafts do not reach the store and valid drafts are normalized`() = runComposeUiTest {
        var additions = 0
        var domains = emptyList<String>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                SharedStrategyDomainListsSheet(
                    onDismiss = {},
                    lists = listOf(DomainList("default", "Default", listOf("example.org"), isBuiltIn = true)),
                    onToggle = {}, onDelete = {}, onReset = {}, enabled = true, labels = labels,
                    onAdd = { _, sites ->
                        additions++
                        domains = sites
                    },
                )
            }
        }
        onNodeWithTag("domain_list_add_fab").performClick()
        onNodeWithTag("add_list_name").performTextReplacement("Test")
        onNodeWithTag("add_list_sites").performTextReplacement("bad host")
        onNodeWithTag("add_list_confirm").performClick()
        onNodeWithText("Invalid").assertIsDisplayed()
        runOnIdle { assertEquals(0, additions) }
        onNodeWithTag("add_list_sites").performTextReplacement(" example.org \n\n second.example ")
        onNodeWithTag("add_list_confirm").performClick()
        runOnIdle {
            assertEquals(1, additions)
            assertEquals(listOf("example.org", "second.example"), domains)
        }
    }

    private val labels = StrategyDomainListLabels(
        title = "Lists", reset = "Reset", add = "Add", count = { "$it sites" }, delete = "Delete",
        addTitle = "New list", name = "Name", sites = "Sites", invalid = "Invalid", save = "Save", cancel = "Cancel",
    )
}
