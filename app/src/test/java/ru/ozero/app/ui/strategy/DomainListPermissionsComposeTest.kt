package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DomainListPermissionsComposeTest : StrategyScreenFixture() {
    @Test
    fun selectionOnlyHidesTheEditorAndPreservesToggling() {
        val editable = mutableStateOf(true)
        val events = mutableListOf<String>()
        val labels = StrategyDomainListLabels(
            "Lists", "Reset", "Add", { it.toString() }, "Remove",
            "Create", "Name", "Sites", "Invalid", "Save", "Cancel",
        )
        val add: (String, List<String>) -> Unit = { name, _ -> events.add(name) }
        val delete: (String) -> Unit = { events.add("delete $it") }
        val reset: () -> Unit = { events.add("reset") }
        compose.setContent {
            OzeroTheme {
                SharedStrategyDomainListsSheet(
                    onDismiss = {},
                    labels = labels,
                    lists = listOf(DomainList("custom", "Personal", listOf("example.org"))),
                    onToggle = { events.add("toggle $it") },
                    onAdd = if (editable.value) add else null,
                    onDelete = if (editable.value) delete else null,
                    onReset = if (editable.value) reset else null,
                    enabled = true,
                )
            }
        }
        compose.onNodeWithText("Reset").assertIsDisplayed()
        compose.onNodeWithTag("domain_list_delete_custom").assertIsDisplayed()
        compose.onNodeWithTag("domain_list_add_fab").performClick()
        compose.onNodeWithTag("add_list_name").assertIsDisplayed()
        compose.runOnIdle { editable.value = false }
        compose.onNodeWithTag("add_list_name").assertDoesNotExist()
        compose.onNodeWithText("Reset").assertDoesNotExist()
        compose.onNodeWithTag("domain_list_delete_custom").assertDoesNotExist()
        compose.onNodeWithTag("domain_list_add_fab").assertDoesNotExist()
        compose.onNodeWithTag("domain_list_toggle_custom").performClick()
        compose.runOnIdle { assertEquals(listOf("toggle custom"), events) }
    }
}
