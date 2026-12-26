package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso.pressBack
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingRegionSelector
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RoutingRegionSelection
import ru.ozero.shared.routingui.RuleSetKind

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingRegionComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun directRegionIndicatorIsRemovedTogetherWithTheSelectedCountry() {
        val config = mutableStateOf(RoutingRegionSelection.select(RoutingConfig(), "CA", directAllowed = true))
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config = config.value,
                    directAllowed = true,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithText("Canada (CA)").assertExists()
        compose.onNodeWithText("routing_region_direct").assertExists()
        compose.onNodeWithText("routing_region_vpn").assertDoesNotExist()
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.clear").performClick()
        compose.onNodeWithText("routing_region_direct").assertDoesNotExist()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(null, RoutingRegionSelection.selectedCountry(config.value)) }
    }

    @Test
    fun regionPickerSearchesByNameAndCodeAndSavesTheSelectedCountry() {
        val config = mutableStateOf(RoutingConfig())
        var saved = 0
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config = config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        saved++
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("Canada")
        compose.onNodeWithTag("region.country.CA").performScrollTo().performClick()
        compose.onNodeWithText("Canada (CA)").assertExists()
        compose.onNodeWithText("routing_region_vpn").assertExists()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("ca", RoutingRegionSelection.selectedCountry(config.value))
            assertEquals(RoutingGroupAction.Auto, config.value.groups.single().action)
            assertEquals(1, saved)
        }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.onNodeWithTag("region.country.US").performScrollTo().performClick()
        compose.onNodeWithText("United States (US)").assertExists()
        compose.runOnIdle {
            assertEquals("us", RoutingRegionSelection.selectedCountry(config.value))
            assertEquals(RoutingGroupAction.Auto, config.value.groups.single().action)
            assertEquals(2, saved)
        }
    }

    @Test
    fun changingAndClearingRegionKeepsManualAndEditedRegionRulesAfterReload() {
        val manual = RoutingGroup(
            "manual", "Work", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("private.example")),
        )
        val original = RoutingRegionSelection.select(RoutingConfig(groups = listOf(manual)), "US", directAllowed = true)
        val editedRegion = original.groups.last().copy(name = "Custom US rules")
        val config = mutableStateOf(original.copy(groups = listOf(manual, editedRegion)))
        var stored = RoutingConfigCodec.toJson(config.value)
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = true,
                    onChange = { next ->
                        stored = RoutingConfigCodec.toJson(next)
                        config.value = RoutingConfigCodec.fromJson(stored)
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("CA")
        compose.onNodeWithTag("region.country.CA").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(manual, editedRegion), config.value.groups.take(2))
            assertEquals("ca", RoutingRegionSelection.selectedCountry(RoutingConfigCodec.fromJson(stored)))
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.clear").performClick()
        compose.runOnIdle {
            val reloaded = RoutingConfigCodec.fromJson(stored)
            assertEquals(listOf(manual, editedRegion), reloaded.groups)
            assertEquals(null, RoutingRegionSelection.selectedCountry(reloaded))
        }
    }

    @Test
    fun regionPickerUsesActualSavedActionForDirectAndAuto() {
        val config = mutableStateOf(RoutingRegionSelection.select(RoutingConfig(), "RU", directAllowed = true))
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                )
            }
        }
        compose.onNodeWithText("routing_region_direct").assertExists()

        compose.runOnIdle { config.value = RoutingRegionSelection.select(config.value, "US", directAllowed = false) }
        compose.onNodeWithText("routing_region_vpn").assertExists()
        compose.onNodeWithText("routing_region_direct").assertDoesNotExist()
    }

    @Test
    fun regionPickerExplainsDefaultAndSameFallbackEffects() {
        val config = mutableStateOf(RoutingPresets.russia())
        val directAllowed = mutableStateOf(true)
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = directAllowed.value,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                )
            }
        }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithText("routing_region_default_effect").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()

        compose.runOnIdle { config.value = RoutingConfig(finalAction = RoutingGroupAction.Direct) }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithText("routing_region_same_fallback").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()

        compose.runOnIdle {
            config.value = RoutingConfig()
            directAllowed.value = false
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithText("routing_region_windows_effect").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()

        compose.runOnIdle { directAllowed.value = true }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithText("routing_region_default_effect").assertDoesNotExist()
        compose.onNodeWithText("routing_region_same_fallback").assertDoesNotExist()
        compose.onNodeWithText("routing_region_windows_effect").assertDoesNotExist()
    }

    @Test
    fun regionPickerShowsNoResultsAndCancelKeepsTheCurrentConfig() {
        val config = mutableStateOf(RoutingConfig())
        var changes = 0
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        changes++
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithText("routing_region_none").assertExists()
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("no-such-country")
        compose.onNodeWithText("routing_region_no_results").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(RoutingConfig(), config.value)
            assertEquals(0, changes)
        }
    }

    @Test
    fun regionPickerExplainsGroupIdRemoteIdAndCapacityErrors() {
        val groupIdConflict = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "region-auto-us", "User group", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("private.example")),
                ),
            ),
        )
        val config = mutableStateOf(groupIdConflict)
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.onNodeWithTag("region.country.US").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_error_group_id").assertExists()
        compose.runOnIdle { assertEquals(groupIdConflict, config.value) }
        compose.onNodeWithTag("region.cancel").performClick()

        val remoteConflict = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "custom", "Custom", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(
                        remoteRuleSets = listOf(
                            RemoteRuleSet(
                                "region-geoip-ca", "https://example.org/custom.srs", RuleSetKind.IP,
                            ),
                        ),
                    ),
                ),
            ),
        )
        compose.runOnIdle { config.value = remoteConflict }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("CA")
        compose.onNodeWithTag("region.country.CA").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_error_rule_set_id").assertExists()
        compose.onNodeWithTag("region.search").performTextClearance()
        compose.onNodeWithText("routing_region_error_rule_set_id").assertDoesNotExist()
        compose.onNodeWithTag("region.cancel").performClick()

        val full = RoutingConfig(
            groups = List(RoutingModelRules.MAX_GROUPS) { index ->
                RoutingGroup(
                    "group-$index", "Group $index", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf("host-$index.example")),
                )
            },
        )
        compose.runOnIdle { config.value = full }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("BR")
        compose.onNodeWithTag("region.country.BR").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_error_limit").assertExists()
        compose.runOnIdle { assertEquals(full, config.value) }
    }

    @Test
    fun regionPickerKeepsDialogOpenWhenSavingFailsAndCanClearAfterSuccess() {
        val config = mutableStateOf(RoutingRegionSelection.select(RoutingConfig(), "CA", directAllowed = false))
        var allowSave = false
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = { next ->
                        if (allowSave) config.value = next
                        allowSave
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.clear").performClick()
        compose.onNodeWithText("routing_region_save_failed").assertExists()
        compose.onNodeWithTag("region.dialog").assertExists()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.onNodeWithText("routing_region_save_failed").assertDoesNotExist()
        compose.onNodeWithTag("region.country.US").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_save_failed").assertExists()
        compose.runOnIdle { allowSave = true }
        compose.onNodeWithTag("region.clear").performClick()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<RoutingGroup>(), config.value.groups) }
    }

    @Test
    fun regionPickerDisablesSelectionWhileBusyAndDismissesWithoutSaving() {
        val enabled = mutableStateOf(true)
        val config = mutableStateOf(RoutingConfig())
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    enabled = enabled.value,
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithTag("region.country.US").assertIsNotEnabled()
        compose.onNodeWithTag("region.clear").assertIsNotEnabled()
        compose.onNodeWithTag("region.cancel").performClick()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(RoutingConfig(), config.value) }
    }

    @Test
    fun regionPickerDismissesOnBackWithoutSaving() {
        val config = mutableStateOf(RoutingConfig())
        var parentBacks = 0
        compose.setContent {
            OzeroTheme {
                BackHandler { parentBacks++ }
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.dialog").assertExists()
        pressBack()
        compose.waitForIdle()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, parentBacks) }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, parentBacks)
            assertEquals(RoutingConfig(), config.value)
            compose.activity.onBackPressedDispatcher.onBackPressed()
            assertEquals(1, parentBacks)
        }
    }
}
