package ru.ozero.app.ui.servers

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corestorage.entity.ServerEntity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServersSelectionComposeTest {
    @get:Rule
    val rule = createComposeRule()

    private val catalog = listOf(
        server("a", "DE"),
        server("b", "NL"),
        server("c", "NL", "trojan"),
    )
    private val state = mutableStateOf<ServersUiState>(ServersUiState.Loading)
    private val actions = mutableListOf<String>()
    private val content get() = state.value as ServersUiState.Content

    private fun server(id: String, country: String, protocol: String = "vless") =
        ServerEntity(
            id = id,
            country = country,
            protocol = protocol,
            role = "both",
            uri = "$protocol://$id",
            port = 443,
        )

    private fun show() {
        rule.setContent {
            OzeroTheme {
                ServersScreenContent(
                    state = state.value,
                    onBack = { actions += "back" },
                    onEntrySelect = { state.value = content.copy(entryId = it) },
                    onExitSelect = { state.value = content.copy(exitId = it) },
                    onSavePair = { actions += "save ${content.entryId} ${content.exitId}" },
                    onClearPair = {
                        actions += "clear"
                        state.value = content.copy(entryId = null, exitId = null)
                    },
                )
            }
        }
    }

    private fun select(entry: Boolean, id: String) {
        val dropdown = if (entry) ServersTestTags.ENTRY_DROPDOWN else ServersTestTags.EXIT_DROPDOWN
        val prefix = if (entry) ServersTestTags.ENTRY_OPTION_PREFIX else ServersTestTags.EXIT_OPTION_PREFIX
        rule.onNodeWithTag(dropdown).performScrollTo().performClick()
        rule.onNodeWithTag(prefix + id).performClick()
        rule.onNodeWithTag(prefix + id).assertDoesNotExist()
        val selected = catalog.single { it.id == id }
        rule.onNodeWithTag(dropdown).assertTextContains("${selected.country} - ${selected.protocol} (both)")
    }

    private fun checkPair(entry: String? = null, exit: String? = null) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        if (entry == null || exit == null) {
            rule.onNodeWithText(app.getString(R.string.servers_preview_unset)).assertExists()
            rule.onNodeWithTag(ServersTestTags.SAVE).assertIsNotEnabled()
            rule.onNodeWithTag(ServersTestTags.CLEAR).assertIsNotEnabled()
        } else {
            rule.onNodeWithText(app.getString(R.string.servers_preview_format, entry, "vless", exit, "vless"))
                .assertExists()
            rule.onNodeWithTag(ServersTestTags.SAVE).assertIsEnabled()
            rule.onNodeWithTag(ServersTestTags.CLEAR).assertIsEnabled()
        }
    }

    @Test
    fun pairMustBeDistinctAndSupportedAndSavePreservesDirection() {
        state.value = ServersUiState.Content(catalog, null, null)
        show()
        checkPair()
        select(entry = false, id = "b")
        checkPair()
        select(entry = true, id = "b")
        checkPair()
        select(entry = true, id = "c")
        checkPair()
        select(entry = true, id = "a")
        checkPair("DE", "NL")
        rule.onNodeWithTag(ServersTestTags.SAVE).performScrollTo().performClick()
        select(entry = false, id = "c")
        checkPair()
        select(entry = false, id = "a")
        select(entry = true, id = "b")
        checkPair("NL", "DE")
        rule.onNodeWithTag(ServersTestTags.SAVE).performScrollTo().performClick()
        rule.onNodeWithTag(ServersTestTags.CLEAR).performScrollTo().performClick()
        checkPair()
        rule.onNodeWithTag(ServersTestTags.ENTRY_DROPDOWN).assertTextContains("-")
        rule.onNodeWithTag(ServersTestTags.EXIT_DROPDOWN).assertTextContains("-")
        rule.onNodeWithTag(ServersTestTags.BACK).performClick()
        rule.runOnIdle { assertEquals(listOf("save a b", "save b a", "clear", "back"), actions) }
    }

    @Test
    @Config(qualifiers = "w320dp-h600dp")
    fun catalogRefreshInvalidatesMissingIdsAndClosesOpenMenu() {
        show()
        rule.onNodeWithTag(ServersTestTags.LOADING).assertExists()
        rule.runOnIdle { state.value = ServersUiState.Empty }
        rule.onNodeWithTag(ServersTestTags.LOADING).assertDoesNotExist()
        rule.onNodeWithTag(ServersTestTags.EMPTY).assertExists()
        val pair = ServersUiState.Content(catalog, "a", "b")
        rule.runOnIdle { state.value = pair }
        checkPair("DE", "NL")
        rule.runOnIdle { state.value = pair.copy(servers = catalog.drop(1)) }
        checkPair()
        rule.onNodeWithTag(ServersTestTags.ENTRY_DROPDOWN).assertTextContains("-")
        rule.runOnIdle { state.value = pair.copy(servers = catalog.take(1)) }
        checkPair()
        rule.onNodeWithTag(ServersTestTags.EXIT_DROPDOWN).performClick()
        rule.onNodeWithTag(ServersTestTags.EXIT_OPTION_PREFIX + "a").assertExists()
        rule.runOnIdle { state.value = ServersUiState.Loading }
        rule.onNodeWithTag(ServersTestTags.PREVIEW).assertDoesNotExist()
        rule.runOnIdle { state.value = pair.copy(servers = catalog.reversed()) }
        rule.onNodeWithTag(ServersTestTags.EXIT_OPTION_PREFIX + "a").assertDoesNotExist()
        checkPair("DE", "NL")
        rule.runOnIdle { assertEquals(emptyList<String>(), actions) }
    }
}
