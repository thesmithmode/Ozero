package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiSiteResult
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCandidate
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCatalog
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategies
import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategy

@OptIn(ExperimentalTestApi::class)
internal class DesktopByeDpiStrategyScreenTest {
    @Test
    fun `incomplete scan does not offer a previous results button`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(groupName = "General", groupId = "general", total = 89),
                        options = fastStrategyOptions(),
                        canStart = true, canApply = true, onBack = {}, onStart = {}, onStop = {}, onApply = {},
                    )
                }
            }
        }
        onNodeWithTag("strategy_previous").assertDoesNotExist()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_previous", "en")).assertDoesNotExist()
    }

    @Test
    fun `historical scan restores group without extra warnings or auto applying`() = runComposeUiTest {
        val result = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-s1", "-s1"),
            listOf(DesktopByeDpiSiteResult("example.com", 24, 206)),
        )
        val starts = mutableListOf<String>()
        val applied = mutableListOf<DesktopByeDpiStrategyResult>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier,
                        DesktopByeDpiStrategyState(
                            groupName = "Telegram", groupId = "telegram_lite",
                            completedAtMillis = 1_764_000_000_000, total = 1, results = listOf(result),
                        ),
                        options = fastStrategyOptions(),
                        canStart = true, canApply = true, onBack = {}, onStart = starts::add,
                        onStop = {}, onApply = applied::add,
                    )
                }
            }
        }
        onNodeWithText("The network may have changed", substring = true).assertDoesNotExist()
        onNodeWithText("Telegram · 1 / 1", substring = true).assertDoesNotExist()
        onNodeWithText(DesktopStrings.get("domain_lists_title", "en"), substring = true).assertDoesNotExist()
        assertEquals(emptyList<String>(), starts)
        assertEquals(emptyList<DesktopByeDpiStrategyResult>(), applied)
        onNodeWithTag("strategy_test_start_btn").performClick()
        runOnIdle { assertEquals(listOf("telegram_lite"), starts) }
        val apply = DesktopStrings.get("strategy_test_apply", "en")
        onNodeWithTag("strategy_results").performScrollToNode(hasText(apply))
        onNodeWithText(apply).performClick()
        runOnIdle { assertEquals(listOf(result), applied) }
    }

    @Test
    fun `late history preserves manual selection and VPN lock blocks applying and saving results`() = runComposeUiTest {
        val state = mutableStateOf(DesktopByeDpiStrategyState())
        val unlocked = mutableStateOf(false)
        val starts = mutableListOf<String>()
        val applied = mutableListOf<DesktopByeDpiStrategyResult>()
        val result = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-s1", "-s1"),
            listOf(DesktopByeDpiSiteResult("example.com", 24, 206)),
        )
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(360.dp, 640.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, state.value, options = fastStrategyOptions(),
                        canStart = unlocked.value, canApply = unlocked.value,
                        onBack = {}, onStart = starts::add, onStop = {}, onApply = applied::add,
                    )
                }
            }
        }
        onNodeWithTag("domain_lists_btn").performClick()
        onNodeWithTag("domain_list_toggle_general").performScrollTo().performClick()
        onNodeWithTag("domain_lists_sheet").performSemanticsAction(SemanticsActions.Dismiss)
        runOnIdle {
            state.value = DesktopByeDpiStrategyState(groupId = "general", total = 1, results = listOf(result))
        }
        val warning = DesktopStrings.get("strategy_test_vpn_running_error", "en")
        onNodeWithText(warning).assertIsDisplayed()
        onNodeWithTag("strategy_test_start_btn").assertIsNotEnabled()
        onNodeWithTag("strategy_apply_0").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("strategy_save_0").assertIsNotEnabled()
        runOnIdle { unlocked.value = true }
        onNodeWithText(warning).assertDoesNotExist()
        onNodeWithTag("strategy_save_0").assertIsEnabled()
        onNodeWithTag("strategy_apply_0").performClick()
        onNodeWithTag("strategy_test_start_btn").performScrollTo().performClick()
        runOnIdle {
            val selected = DesktopByeDpiStrategyCatalog.defaultGroups - "general"
            assertEquals(listOf(DesktopByeDpiStrategyCatalog.selectionId(selected)), starts)
            assertEquals(listOf(result), applied)
        }
    }

    @Test
    fun `shared rows show the last site without extra details or unsuccessful actions`() = runComposeUiTest {
        val added = mutableListOf<String>()
        val success = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-s1", "-s1"),
            listOf(DesktopByeDpiSiteResult("example.com", 24, 206)),
        )
        val unsupported = DesktopByeDpiStrategyResult(DesktopByeDpiStrategyCandidate("unsupported", null), emptyList())
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(results = listOf(unsupported, success)),
                        options = fastStrategyOptions(),
                        canStart = true, canApply = true, onBack = {}, onStart = {}, onStop = {},
                        onApply = { error("Saving should not apply") },
                        saved = DesktopSavedByeDpiPanel(edit = { _, _, args -> added.add(args) }),
                    )
                }
            }
        }
        onNodeWithTag("strategy_item_1").performScrollTo().assertIsDisplayed()
        onNodeWithText("0/0", substring = true).assertDoesNotExist()
        onNodeWithTag("strategy_apply_1").assertDoesNotExist()
        onNodeWithTag("strategy_save_1").assertDoesNotExist()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_details", "en")).assertDoesNotExist()
        onNodeWithTag("strategy_item_0").performScrollTo()
        onNodeWithText("example.com", substring = true).assertIsDisplayed()
        onNodeWithText("HTTP 206", substring = true).assertDoesNotExist()
        onNodeWithTag("strategy_save_0").performClick()
        runOnIdle { assertEquals(listOf("-s1"), added) }
    }

    @Test
    fun `default website selection matches Android and combines explicit toggles`() = runComposeUiTest {
        val selected = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(),
                        options = fastStrategyOptions(),
                        canStart = true, canApply = true, onBack = {}, onStart = selected::add,
                        onStop = {}, onApply = {},
                    )
                }
            }
        }
        onNodeWithTag("strategy_test_screen").assertIsDisplayed()
        onNodeWithTag("scan_mode_selector").assertIsDisplayed()
        onNodeWithTag("strategy_settings_btn").assertIsDisplayed()
        val defaults = DesktopByeDpiStrategyCatalog.defaultGroups
        assertEquals(5, defaults.size)
        onNodeWithTag("strategy_test_start_btn").performClick()
        runOnIdle { assertEquals(listOf(DesktopByeDpiStrategyCatalog.selectionId(defaults)), selected) }
        onNodeWithTag("domain_lists_btn").performClick()
        onNodeWithTag("domain_list_toggle_general").performScrollTo().performClick()
        onNodeWithTag("domain_list_add_fab").assertDoesNotExist()
        onNodeWithTag("domain_lists_sheet").performSemanticsAction(SemanticsActions.Dismiss)
        onNodeWithTag("strategy_test_start_btn").performClick()
        runOnIdle {
            assertEquals(
                listOf(
                    DesktopByeDpiStrategyCatalog.selectionId(defaults),
                    DesktopByeDpiStrategyCatalog.selectionId(defaults - "general"),
                ),
                selected,
            )
        }
    }

    @Test
    fun `saved result can be removed and a failed removal remains visible`() = runComposeUiTest {
        val entries = mutableStateOf(DesktopSavedByeDpiStrategies.edit(emptyList(), null, "", "-s1"))
        val removed = mutableListOf<String>()
        var allowDelete = false
        val result = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-s1", "-s1"),
            listOf(DesktopByeDpiSiteResult("example.com", 24, 206)),
        )
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(results = listOf(result)),
                        options = fastStrategyOptions(),
                        canStart = true, canApply = true, onBack = {}, onStart = {}, onStop = {}, onApply = {},
                        saved = DesktopSavedByeDpiPanel(entries = entries.value, delete = { id ->
                            removed += id
                            if (allowDelete) entries.value = entries.value.filterNot { it.id == id }
                            allowDelete
                        }),
                    )
                }
            }
        }
        val id = entries.value.single().id
        onNodeWithTag("strategy_save_0").performScrollTo().assertIsEnabled().performClick()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_library_failed", "en")).assertIsDisplayed()
        runOnIdle {
            assertEquals(id, entries.value.single().id)
            allowDelete = true
        }
        onNodeWithTag("strategy_save_0").performClick()
        runOnIdle {
            assertEquals(listOf(id, id), removed)
            assertEquals(emptyList<DesktopSavedByeDpiStrategy>(), entries.value)
        }
    }

    @Test
    fun `reset restores the default built in groups`() = runComposeUiTest {
        val starts = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(), options = fastStrategyOptions(),
                        canStart = true, canApply = true,
                        onBack = {}, onStart = starts::add, onStop = {}, onApply = {},
                    )
                }
            }
        }
        onNodeWithTag("domain_lists_btn").performClick()
        onNodeWithTag("domain_list_toggle_general").performScrollTo().performClick()
        onNodeWithText(DesktopStrings.get("domain_list_reset_defaults", "en")).performClick()
        onNodeWithTag("domain_lists_sheet").performSemanticsAction(SemanticsActions.Dismiss)
        onNodeWithTag("strategy_test_start_btn").performClick()
        runOnIdle {
            val defaults = DesktopByeDpiStrategyCatalog.selectionId(DesktopByeDpiStrategyCatalog.defaultGroups)
            assertEquals(listOf(defaults), starts)
        }
    }

    @Test
    fun `scan summary appears when a run starts but is absent in idle`() = runComposeUiTest {
        val state = mutableStateOf(DesktopByeDpiStrategyState())
        val summary = DesktopStrings.get("domain_lists_title", "en") +
            " (${DesktopByeDpiStrategyCatalog.defaultGroups.size})"
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, state.value, options = fastStrategyOptions(),
                        canStart = true, canApply = true,
                        onBack = {}, onStart = { state.value = DesktopByeDpiStrategyState(running = true) },
                        onStop = {}, onApply = {},
                    )
                }
            }
        }
        onNodeWithText(summary, substring = true).assertDoesNotExist()
        onNodeWithTag("strategy_test_start_btn").performClick()
        onNodeWithText(summary, substring = true).assertIsDisplayed()
    }

    @Test
    fun `missing package site assets cannot launch a strategy test`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(),
                        options = fastStrategyOptions(),
                        canStart = true, canApply = true, onBack = {},
                        onStart = { error("Missing assets started a probe") }, onStop = {}, onApply = {},
                        loadGroups = { error("Missing bundled resource") },
                    )
                }
            }
        }
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_assets_missing", "en")).assertIsDisplayed()
        onNodeWithTag("strategy_test_start_btn").assertIsNotEnabled()
        onNodeWithTag("domain_lists_btn").assertIsNotEnabled()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `running and pending cleanup block edits until explicit stop finishes`(cleanup: Boolean) = runComposeUiTest {
        val state = mutableStateOf(DesktopByeDpiStrategyState(running = !cleanup, cleanupPending = cleanup))
        var stops = 0
        var starts = 0
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, state.value, options = fastStrategyOptions(),
                        canStart = true, canApply = true,
                        onBack = {}, onStart = { starts++ }, onStop = {
                            stops++
                            state.value = DesktopByeDpiStrategyState()
                        },
                        onApply = {},
                    )
                }
            }
        }
        onNodeWithTag("domain_lists_btn").assertIsNotEnabled()
        onNodeWithTag("strategy_test_start_btn").assertDoesNotExist()
        onNodeWithTag("saved_strategies_btn").performClick()
        onNodeWithTag("add_manual_button").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("saved_strategies_sheet").performSemanticsAction(SemanticsActions.Dismiss)
        onNodeWithTag("strategy_test_stop_btn").performScrollTo().assertIsDisplayed().performClick()
        onNodeWithTag("strategy_test_stop_btn").assertDoesNotExist()
        onNodeWithTag("strategy_test_start_btn").performScrollTo().assertIsEnabled().performClick()
        onNodeWithTag("saved_strategies_btn").performClick()
        onNodeWithTag("add_manual_button").performScrollTo().assertIsEnabled()
        runOnIdle {
            assertEquals(1, stops)
            assertEquals(1, starts)
        }
    }

    @Test
    fun `failed strategy save retains inputs and only a successful retry adds it`() = runComposeUiTest {
        val entries = mutableStateOf(emptyList<DesktopSavedByeDpiStrategy>())
        val attempts = mutableListOf<Pair<String, String>>()
        var allowSave = false
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(),
                        options = fastStrategyOptions(),
                        canStart = true, canApply = true, onBack = {}, onStart = {}, onStop = {}, onApply = {},
                        saved = DesktopSavedByeDpiPanel(
                            entries = entries.value,
                            edit = { id, name, args ->
                                attempts += name to args
                                if (allowSave) {
                                    entries.value = DesktopSavedByeDpiStrategies.edit(entries.value, id, name, args)
                                }
                                allowSave
                            },
                        ),
                    )
                }
            }
        }
        onNodeWithTag("saved_strategies_btn").performClick()
        onNodeWithTag("add_manual_button").performClick()
        onNodeWithTag("saved_strategy_confirm").assertIsNotEnabled()
        onNodeWithTag("saved_strategy_name").performTextInput("Retry candidate")
        onNodeWithTag("saved_strategy_command").performTextInput("-s2")
        onNodeWithTag("saved_strategy_confirm").performClick()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_library_failed", "en")).assertIsDisplayed()
        assertEquals(emptyList<DesktopSavedByeDpiStrategy>(), entries.value)
        runOnIdle { allowSave = true }
        onNodeWithTag("saved_strategy_confirm").performClick()
        onNodeWithText("Retry candidate").assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_library_failed", "en")).assertDoesNotExist()
        runOnIdle {
            assertEquals(listOf("Retry candidate" to "-s2", "Retry candidate" to "-s2"), attempts)
            assertEquals("-s2", entries.value.single().args)
        }
    }

    @Test
    fun `manual saved strategy stays unapplied until its explicit Apply action`() = runComposeUiTest {
        val entries = mutableStateOf(emptyList<DesktopSavedByeDpiStrategy>())
        val active = mutableStateOf<String?>(null)
        val applied = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(),
                        options = fastStrategyOptions(),
                        canStart = true, canApply = true, onBack = {}, onStart = {}, onStop = {}, onApply = {},
                        saved = DesktopSavedByeDpiPanel(
                            entries = entries.value,
                            activeArgs = active.value,
                            edit = { id, name, args ->
                                entries.value = DesktopSavedByeDpiStrategies.edit(entries.value, id, name, args)
                                true
                            },
                            pin = { id, pinned ->
                                entries.value = entries.value.map { if (it.id == id) it.copy(pinned = pinned) else it }
                                true
                            },
                            apply = { id ->
                                applied += id
                                active.value = entries.value.single { it.id == id }.args
                                true
                            },
                        ),
                    )
                }
            }
        }
        onNodeWithTag("saved_strategies_btn").performClick()
        onNodeWithTag("add_manual_button").performClick()
        onNodeWithTag("saved_strategy_name").performTextInput("Candidate")
        onNodeWithTag("saved_strategy_command").performTextInput("-s2")
        onNodeWithTag("saved_strategy_confirm").performClick()
        onNodeWithText("Candidate").assertIsDisplayed()
        val id = runOnIdle {
            assertEquals(emptyList<String>(), applied)
            entries.value.single().id
        }
        onNodeWithContentDescription(DesktopStrings.get("saved_strategy_pin", "en")).performClick()
        onNodeWithContentDescription(DesktopStrings.get("saved_strategy_unpin", "en")).assertIsDisplayed()
        runOnIdle { assertEquals(true, entries.value.single().pinned) }
        onNodeWithText(DesktopStrings.get("saved_strategy_apply", "en")).performClick()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_active", "en")).assertDoesNotExist()
        onNodeWithText(DesktopStrings.get("saved_strategy_apply", "en")).assertIsDisplayed()
        onNodeWithTag("saved_apply_$id").assertIsNotEnabled()
        runOnIdle { assertEquals(listOf(id), applied) }
    }
}
