package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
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
    fun `incomplete scan offers explicit previous results`() = runComposeUiTest {
        var opened = 0
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(groupName = "General", groupId = "general", total = 89),
                        canStart = true, canApply = true, onBack = {}, onStart = {}, onStop = {},
                        onApply = {}, onShowPrevious = { opened++ },
                    )
                }
            }
        }
        onNodeWithTag("desktop-byedpi-strategy-previous").assertIsDisplayed().performClick()
        runOnIdle { assertEquals(1, opened) }
    }

    @Test
    fun `historical scan restores group and warns without auto applying`() = runComposeUiTest {
        val result = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-s1", "-s1"),
            listOf(DesktopByeDpiSiteResult("example.com", 24, 206)),
        )
        var starts = 0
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
                        canStart = true, canApply = true, onBack = {}, onStart = { starts++ },
                        onStop = {}, onApply = applied::add,
                    )
                }
            }
        }
        onNodeWithText("Telegram (основные)").assertIsDisplayed()
        onNodeWithText("The network may have changed", substring = true).assertIsDisplayed()
        assertEquals(0, starts)
        assertEquals(emptyList<DesktopByeDpiStrategyResult>(), applied)
        val apply = DesktopStrings.get("strategy_test_apply", "en")
        onNodeWithTag("desktop-byedpi-strategy-screen").performScrollToNode(hasText(apply))
        onNodeWithText(apply).performClick()
        runOnIdle { assertEquals(listOf(result), applied) }
    }

    @Test
    fun `default website selection matches Android and combines explicit toggles`() = runComposeUiTest {
        val selected = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(),
                        canStart = true, canApply = true, onBack = {}, onStart = selected::add,
                        onStop = {}, onApply = {},
                    )
                }
            }
        }
        val defaults = DesktopByeDpiStrategyCatalog.defaultGroups
        assertEquals(5, defaults.size)
        onNodeWithTag("desktop-byedpi-strategy-start").performClick()
        runOnIdle { assertEquals(listOf(DesktopByeDpiStrategyCatalog.selectionId(defaults)), selected) }
        onNodeWithTag("desktop-byedpi-strategy-group").performClick()
        onNodeWithTag("desktop-byedpi-strategy-group-general").performClick()
        onNodeWithTag("desktop-byedpi-strategy-groups-done").performScrollTo().performClick()
        onNodeWithTag("desktop-byedpi-strategy-start").performClick()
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
    fun `missing package site assets cannot launch a strategy test`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, DesktopByeDpiStrategyState(),
                        canStart = true, canApply = true, onBack = {},
                        onStart = { error("Missing assets started a probe") }, onStop = {}, onApply = {},
                        loadGroups = { error("Missing bundled resource") },
                    )
                }
            }
        }
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_assets_missing", "en")).assertIsDisplayed()
        onNodeWithTag("desktop-byedpi-strategy-start").assertIsNotEnabled()
        onNodeWithTag("desktop-byedpi-strategy-group").assertIsNotEnabled()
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
                        Modifier, state.value, canStart = true, canApply = true,
                        onBack = {}, onStart = { starts++ }, onStop = {
                            stops++
                            state.value = DesktopByeDpiStrategyState()
                        },
                        onApply = {},
                    )
                }
            }
        }
        onNodeWithTag("desktop-byedpi-strategy-group").assertIsNotEnabled()
        onNodeWithTag("desktop-byedpi-strategy-start").assertDoesNotExist()
        onNodeWithTag("desktop-byedpi-saved").performScrollTo().performClick()
        onNodeWithTag("desktop-byedpi-saved-add").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("desktop-byedpi-strategy-stop").performScrollTo().assertIsDisplayed().performClick()
        onNodeWithTag("desktop-byedpi-strategy-stop").assertDoesNotExist()
        onNodeWithTag("desktop-byedpi-strategy-start").performScrollTo().assertIsEnabled().performClick()
        onNodeWithTag("desktop-byedpi-saved-add").performScrollTo().assertIsEnabled()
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
        onNodeWithTag("desktop-byedpi-saved").performClick()
        onNodeWithTag("desktop-byedpi-saved-add").performClick()
        onNodeWithTag("desktop-byedpi-saved-confirm").assertIsNotEnabled()
        onNodeWithTag("desktop-byedpi-saved-name").performTextInput("Retry candidate")
        onNodeWithTag("desktop-byedpi-saved-args").performTextInput("-s2")
        onNodeWithTag("desktop-byedpi-saved-confirm").performClick()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_library_failed", "en")).assertIsDisplayed()
        assertEquals(emptyList<DesktopSavedByeDpiStrategy>(), entries.value)
        runOnIdle { allowSave = true }
        onNodeWithTag("desktop-byedpi-saved-confirm").performClick()
        onNodeWithText("Retry candidate").assertIsDisplayed()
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
        onNodeWithTag("desktop-byedpi-saved").performClick()
        onNodeWithTag("desktop-byedpi-saved-add").performClick()
        onNodeWithTag("desktop-byedpi-saved-name").performTextInput("Candidate")
        onNodeWithTag("desktop-byedpi-saved-args").performTextInput("-s2")
        onNodeWithTag("desktop-byedpi-saved-confirm").performClick()
        onNodeWithText("Candidate").assertIsDisplayed()
        val id = runOnIdle {
            assertEquals(emptyList<String>(), applied)
            entries.value.single().id
        }
        onNodeWithTag("desktop-byedpi-saved-menu-$id").performClick()
        onNodeWithText(DesktopStrings.get("saved_strategy_pin", "en")).performClick()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_pinned", "en")).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("saved_strategy_apply", "en")).performClick()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_active", "en")).assertIsDisplayed()
        runOnIdle { assertEquals(listOf(id), applied) }
    }
}
