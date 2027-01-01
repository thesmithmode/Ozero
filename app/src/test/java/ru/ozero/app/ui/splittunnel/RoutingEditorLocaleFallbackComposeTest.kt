package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routing.RoutingRegionSelector
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingRegionSelection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingEditorLocaleFallbackComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unknownImportedCountryCanBeReplacedAfterFailedSaveAndCancellation() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val initial = RoutingRegionSelection.select(RoutingConfig(), "ZZ", false)
            val config = mutableStateOf(initial)
            var saves = 0
            compose.setContent {
                OzeroTheme {
                    RoutingRegionSelector(
                        config = config.value,
                        directAllowed = false,
                        onChange = {
                            saves++
                            if (saves == 1) {
                                false
                            } else {
                                config.value = it
                                true
                            }
                        },
                        localizedText = { it },
                        tag = "region",
                    )
                }
            }
            compose.onNodeWithText("routing_region_none").assertExists()
            compose.onNodeWithTag("region.open").performClick()
            compose.onNodeWithTag("region.search").performTextInput("XK")
            val name = Locale("", "XK").getDisplayCountry(Locale.ENGLISH).ifBlank { "XK" }
            compose.onNodeWithText("$name (XK)").assertExists()
            compose.onNodeWithTag("region.country.XK").performScrollTo().performClick()
            compose.onNodeWithText("routing_region_save_failed").assertExists()
            compose.onNodeWithTag("region.cancel").performClick()
            compose.runOnIdle { assertEquals(initial, config.value) }
            compose.onNodeWithTag("region.open").performClick()
            compose.onNodeWithTag("region.search").performTextInput("XK")
            compose.onNodeWithTag("region.country.XK").performScrollTo().performClick()
            compose.onNodeWithTag("region.dialog").assertDoesNotExist()
            compose.onNodeWithText("$name (XK)").assertExists()
            compose.runOnIdle {
                assertEquals("xk", RoutingRegionSelection.selectedCountry(config.value))
                assertEquals(2, saves)
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun defaultAndExplicitLanguageKeepEditedMatchMode() {
        val draft = mutableStateOf(
            RoutingGroupDraft(
                RoutingGroup(
                    "group", "Group", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
        )
        val english = mutableStateOf(false)
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (english.value) {
                        RoutingGroupEditor(
                            draft.value, emptyList(), true, { draft.value = it }, {}, {}, languageTag = "en",
                        )
                    } else {
                        RoutingGroupEditor(draft.value, emptyList(), true, { draft.value = it }, {}, {})
                    }
                }
            }
        }
        compose.onNodeWithText("Совпадение условий").assertExists()
        compose.onNodeWithText("Все типы условий").performClick().assertIsSelected()
        compose.runOnIdle { english.value = true }
        compose.onNodeWithText("Match conditions").assertExists()
        compose.onNodeWithText("All condition types").assertIsSelected()
        compose.onNodeWithText("Any condition").performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(false, draft.value.matchAll) }
        compose.runOnIdle { english.value = false }
        compose.onNodeWithText("Любое условие").assertIsSelected()
    }
}
