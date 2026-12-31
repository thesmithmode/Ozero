package ru.ozero.app.ui.splittunnel

import android.app.Application
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingDnsProviderSelector
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routing.RoutingGroupRow
import ru.ozero.shared.routing.RoutingPolicyDefaults
import ru.ozero.shared.routing.RoutingPolicyPresetLabels
import ru.ozero.shared.routing.RoutingPolicyPresets
import ru.ozero.shared.routing.RoutingRegionSelector
import ru.ozero.shared.routing.defaultRoutingActionLabel
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingRegionSelection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingControlsComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val engines = listOf("warp", "masque", "xray")
    private val transports = mapOf("warp" to "WireGuard", "masque" to "MASQUE", "absent" to "Unavailable")

    @Test
    fun changedPolicyRequiresFreshPresetConfirmationAndFailedWriteCanBeRetried() {
        val config = mutableStateOf(RoutingConfig())
        val attempts = mutableListOf<Boolean>()
        compose.setContent {
            OzeroTheme {
                RoutingPolicyPresets(
                    config = config.value,
                    enabled = true,
                    russiaEnabled = false,
                    rejectChanged = true,
                    labels = RoutingPolicyPresetLabels(
                        "Russia", "Full", "Replace?", "Regional rules", "Full tunnel",
                        "Apply", "Cancel", "Rules changed",
                    ),
                    onApply = { russia ->
                        attempts.add(russia)
                        if (attempts.size == 1) "Write failed" else null
                    },
                )
            }
        }
        val full = compose.onNodeWithTag("routing_preset_full")
        val confirm = compose.onNodeWithTag("routing_preset_confirm")
        compose.onNodeWithTag("routing_preset_russia").assertIsNotEnabled()
        full.performClick()
        compose.runOnIdle { config.value = RoutingConfig(dnsProvider = DnsProvider.QUAD9) }
        confirm.performClick()
        compose.onNodeWithText("Rules changed").assertExists()
        compose.runOnIdle { assertEquals(emptyList<Boolean>(), attempts) }
        compose.onNodeWithTag("routing_preset_cancel").performClick()
        full.performClick()
        compose.onNodeWithText("Rules changed").assertDoesNotExist()
        confirm.performClick()
        compose.onNodeWithText("Write failed").assertExists()
        confirm.performClick()
        compose.onNodeWithTag("routing_preset_dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(false, false), attempts) }
    }

    @Test
    fun fallbackShowsOnlyOneTransportEngineAndPreservesDnsWhenSwitchingVariants() {
        val config = mutableStateOf(RoutingConfig(finalAction = RoutingGroupAction.engine("xray")))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingPolicyDefaults(
                        config = config.value,
                        engines = engines,
                        directAllowed = false,
                        actionLabel = ::defaultRoutingActionLabel,
                        privateLabel = "Private networks",
                        onFinalAction = { config.value = config.value.copy(finalAction = it) },
                        onDnsProvider = { config.value = config.value.copy(dnsProvider = it) },
                        onPrivateDirect = { error("Direct is disabled") },
                        privateModifier = Modifier.testTag("private"),
                        transports = transports,
                    )
                }
            }
        }
        compose.onNodeWithTag("private").assertIsNotEnabled()
        compose.onNodeWithText("Движок xray").assertIsSelected()
        compose.onNodeWithText("Движок masque").assertDoesNotExist()
        compose.onNodeWithText("MASQUE").assertDoesNotExist()
        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick()
        compose.onNodeWithText("Движок warp").performScrollTo().performClick()
        compose.onNodeWithText("WireGuard").assertIsSelected()
        compose.onNodeWithText("Unavailable").assertDoesNotExist()
        compose.onNodeWithText("MASQUE").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("WireGuard").assertIsNotSelected()
        compose.onNodeWithText("Движок masque").assertIsSelected()
        compose.onNodeWithText("Движок warp").assertDoesNotExist()
        compose.onNodeWithTag("routing_dns_provider_google").assertIsSelected()
        compose.runOnIdle {
            assertEquals(RoutingGroupAction.engine("masque"), config.value.finalAction)
            assertEquals(DnsProvider.GOOGLE, config.value.dnsProvider)
        }
        compose.onNodeWithText("Текущий движок").performScrollTo().performClick()
        compose.onNodeWithText("MASQUE").assertDoesNotExist()
        compose.onNodeWithText("Движок warp").assertIsNotSelected()
    }

    @Test
    fun groupTransportChangesRetainUnlistedRuleUntilExplicitRemoval() {
        val group = RoutingGroup(
            "work", "Work", true, RoutingGroupAction.engine("masque"),
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group, ruleSets = setOf("retired-list")))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(
                        draft = draft.value,
                        availableEngineIds = engines,
                        directAllowed = true,
                        onDraftChange = { draft.value = it },
                        onCancel = {},
                        onSave = {},
                        transports = transports,
                    )
                }
            }
        }
        compose.onNodeWithText("MASQUE").assertIsSelected()
        compose.onNodeWithText("WireGuard").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("retired-list").performScrollTo().assertExists()
        compose.onNodeWithTag("routing_catalog_retired-list").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithText("retired-list").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(group.copy(action = RoutingGroupAction.engine("warp")), draft.value.toGroup())
        }
    }

    @Test
    fun localeChangeUpdatesSelectedNameAndEscapeReleaseDismissesOnlyThePicker() {
        val config = RoutingRegionSelection.select(RoutingConfig(), "DE", directAllowed = true)
        val locale = mutableStateOf("en")
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config = config,
                    directAllowed = true,
                    onChange = { error("Keyboard dismissal must not write a policy") },
                    localizedText = { it },
                    modifier = Modifier.padding(4.dp),
                    tag = "country",
                    languageTag = locale.value,
                )
            }
        }
        compose.onNodeWithText("Germany (DE)").assertExists()
        compose.runOnIdle { locale.value = "de" }
        compose.onNodeWithText("Deutschland (DE)").assertExists()
        compose.onNodeWithTag("country.open").performClick()
        compose.onNodeWithTag("country.dialog").assertExists()
        compose.runOnIdle {
            compose.activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F1))
            compose.activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F1))
            compose.activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
        }
        compose.onNodeWithTag("country.dialog").assertExists()
        compose.runOnIdle {
            compose.activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        }
        compose.onNodeWithTag("country.dialog").assertDoesNotExist()
        compose.onNodeWithText("Deutschland (DE)").assertExists()
    }

    @Test
    fun rowUsesCustomActionsAndDnsDefaultsRemainInteractive() {
        val events = mutableListOf<String>()
        val dns = mutableStateOf(DnsProvider.ENGINE)
        compose.setContent {
            OzeroTheme {
                Column {
                    RoutingGroupRow(
                        name = "Work",
                        priority = "1",
                        summary = "Block",
                        enabled = false,
                        canMoveUp = false,
                        canMoveDown = false,
                        editable = true,
                        onToggle = {},
                        onMove = {},
                        onEdit = { events.add("edit") },
                        onRemove = { events.add("remove") },
                        editLabel = "Edit group",
                        removeLabel = "Remove group",
                    )
                    RoutingDnsProviderSelector(dns.value, { dns.value = it })
                }
            }
        }
        compose.onNodeWithText("Edit group").performClick()
        compose.onNodeWithText("Remove group").performClick()
        compose.onNodeWithTag("routing_dns_provider_engine").assertIsSelected()
        compose.onNodeWithTag("routing_dns_provider_quad9").performClick().assertIsSelected()
        compose.runOnIdle {
            assertEquals(listOf("edit", "remove"), events)
            assertEquals(DnsProvider.QUAD9, dns.value)
        }
    }
}
