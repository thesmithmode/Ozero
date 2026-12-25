package ru.ozero.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import ru.ozero.app.ui.about.AboutContent
import ru.ozero.app.ui.components.ExitNodeCard
import ru.ozero.app.ui.components.ExitNodeValue
import ru.ozero.app.ui.components.LakeColors
import ru.ozero.app.ui.components.OzeroBackground
import ru.ozero.app.ui.components.OzeroBackgroundState
import ru.ozero.app.ui.components.TrafficCard
import ru.ozero.app.ui.components.TrafficPeriods
import ru.ozero.app.ui.settings.AutoPriorityRows
import ru.ozero.app.ui.settings.NavRow
import ru.ozero.app.ui.settings.RadioRow
import ru.ozero.app.ui.settings.SectionHeader
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.app.ui.settings.SwitchRow
import ru.ozero.app.ui.settings.engines.FptnTokenCard
import ru.ozero.app.ui.settings.engines.FptnTokenLabels
import ru.ozero.app.ui.settings.engines.MasqueChoice
import ru.ozero.app.ui.settings.engines.MasqueLabels
import ru.ozero.app.ui.settings.engines.MasqueSettingsContent
import ru.ozero.app.ui.settings.engines.OperaLabels
import ru.ozero.app.ui.settings.engines.OperaServerItem
import ru.ozero.app.ui.settings.engines.OperaSettingsContent
import ru.ozero.app.ui.settings.engines.WarpEmptyActions
import ru.ozero.app.ui.settings.engines.WarpEmptyCard
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.app.ui.settings.engines.WarpMasqueTransportSelector

internal class SharedUiChecks(
    private val ui: SemanticsNodeInteractionsProvider,
    private val render: (@Composable () -> Unit) -> Unit,
) {
    private val masqueLabels = MasqueLabels(
        "Masque", "Ready", "Inactive", "Busy", "Register", "Clear", "Confirm", "Transport",
        "Auto", "Enabled", "Consent", "Terms", "Accept", "Cancel",
    )

    private val operaLabels = OperaLabels(
        "Opera", "Auto", "Region", "Mode", "Automatic", "Servers", "Checking", "Failed",
        "Retry", "Empty", emptyList(), listOf("fast" to "Fastest"), null,
    )

    fun settingsRows() {
        val checked = mutableStateOf(false)
        render {
            Column {
                SectionHeader("Network", tag = "network")
                RadioRow(true, "Automatic", enabled = false) { error("Disabled") }
                SwitchRow("Notify", "On disconnect", checked.value) { checked.value = it }
                NavRow("Profiles", "Manage", enabled = false, note = "Locked") { error("Locked") }
            }
        }
        ui.onNodeWithTag("network").assertIsDisplayed()
        ui.onNodeWithText("Automatic").assertIsSelected().assertIsNotEnabled()
        ui.onNodeWithText("Profiles").assertHasNoClickAction()
        ui.onNodeWithText("Locked").assertIsDisplayed()
        ui.onNode(isToggleable()).performClick().assertIsOn()
    }

    fun trafficPeriods() {
        val period = mutableStateOf(30)
        render {
            OzeroBackground(OzeroBackgroundState.Connected, animate = false) {
                val short = period.value == 30
                TrafficCard(
                    "1 KB/s", "2 KB/s", "00:30", "30 KB", "60 KB",
                    if (short) emptyList() else listOf(1f to 2f, 3f to 4f),
                    period.value, { it.toString() }, compact = short,
                ) {
                    TrafficPeriods(listOf(30, 60), period.value, { "$it s" }, { period.value = it })
                }
            }
        }
        ui.onNodeWithText("30 s").assertIsSelected()
        ui.onNodeWithText("60 s").performClick().assertIsSelected()
        ui.onNodeWithText("30 s").performClick().assertIsSelected()
    }

    fun exitNode() {
        val country = mutableStateOf<String?>(null)
        render {
            ExitNodeCard("Location", peers = { error("No peer title") }) {
                ExitNodeValue("", country.value, "City", null, "Unknown")
            }
        }
        ui.onNodeWithText("Unknown").assertIsDisplayed()
        country.value = "Finland"
        ui.onNodeWithText("Finland").assertIsDisplayed()
        country.value = " "
        ui.onNodeWithText("Unknown").assertIsDisplayed()
    }

    fun aboutChannel() {
        val offline = mutableStateOf(true)
        var opened = 0
        var versions = 0
        render {
            OzeroBackground(OzeroBackgroundState.Off) {
                if (offline.value) {
                    AboutContent("Version", "Channel", { opened++ }, enabled = false)
                } else {
                    AboutContent("Version", "Channel", { opened++ }, enabled = true, onVersionClick = { versions++ })
                }
            }
        }
        ui.onNodeWithText("Version").assertHasNoClickAction()
        ui.onNodeWithText("Channel").assertIsNotEnabled()
        offline.value = false
        ui.onNodeWithText("Channel").assertIsEnabled().performClick()
        ui.onNodeWithTag("about_version").performClick()
        assertEquals(1, versions)
        assertEquals(1, opened)
    }

    fun operaSelection() {
        val selected = mutableStateOf<String?>("manual")
        render {
            OperaSettingsContent(
                operaLabels, false, "all", "fast", selected.value, false, false,
                listOf(OperaServerItem("FI", "Helsinki", "192.0.2.1", "manual", "12 ms")),
                {}, {}, {}, { selected.value = it }, {},
            )
        }
        ui.onNodeWithText("12 ms").assertIsSelected()
        ui.onNodeWithText("Fastest").assertDoesNotExist()
        ui.onNodeWithText("Automatic").performClick()
        ui.onNodeWithText("Fastest").assertIsSelected()
        ui.onNodeWithText("Helsinki").performClick().assertIsSelected()
    }

    fun tokenDraft() {
        val draft = mutableStateOf(" ")
        val saving = mutableStateOf(false)
        var saves = 0
        render {
            val hint = if (saving.value) "See t.me/fptn_bot now" else "Request a token"
            FptnTokenCard(
                draft.value, null, FptnTokenLabels("Token", "Access", "Paste", "Save", "Edit", hint),
                true, saving.value, { draft.value = it }, {}, { saves++ }, maskDraft = true,
            )
        }
        ui.onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        draft.value = "draft"
        ui.onNodeWithTag("fptn_token_save").assertIsEnabled().performClick()
        assertEquals(1, saves)
        saving.value = true
        ui.onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        ui.onNodeWithText("See t.me/fptn_bot now").assertExists()
    }

    fun masqueConsent() {
        var opened = ""
        var registrations = 0
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened = uri
            }
        }
        render {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                MasqueSettingsContent(
                    masqueLabels, false, true, false, false, null, MasqueChoice.AUTO, false,
                    { registrations++ }, {}, {}, {},
                )
            }
        }
        ui.onNodeWithText("Register").performClick()
        ui.onNodeWithText("Terms").performClick()
        assertEquals("https://www.cloudflare.com/application/terms/", opened)
        assertEquals(0, registrations)
        ui.onNodeWithText("Accept").performClick()
        assertEquals(1, registrations)
    }

    fun warpMasqueSelectionAndEmptyActions() {
        val selected = mutableStateOf(WarpMasqueChoice.WARP)
        var applied = 0
        var generated = 0
        render {
            Column(Modifier.width(360.dp)) {
                WarpMasqueTransportSelector(
                    selected.value,
                    "AmneziaWG",
                    "MASQUE",
                    "Apply",
                    applyVisible = true,
                    applyEnabled = true,
                    onSelect = { selected.value = it },
                    onApply = { applied++ },
                )
                WarpEmptyCard("No profile", null) {
                    WarpEmptyActions("Generate", "Import", { generated++ }, {})
                }
            }
        }
        ui.onNodeWithTag("warp_transport_awg").assertIsSelected()
        ui.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        ui.onNodeWithTag("warp_transport_apply").performClick()
        assertEquals(1, applied)
        ui.onNodeWithTag("warp_generate_button").performClick()
        ui.onNodeWithTag("warp_import_button_empty").assertIsEnabled()
        assertEquals(1, generated)
    }

    fun lockedSettings() {
        render {
            Column {
                SectionHeader("Advanced")
                SwitchRow("Managed", "Locked", true, "managed", enabled = false, switchTestTag = "locked") {
                    error("Locked")
                }
                ExitNodeCard("Location", peerTitle = "Peers", peers = { Text("2") }) { Text("Finland") }
            }
        }
        ui.onNodeWithText("Advanced").assertIsDisplayed()
        ui.onNodeWithTag("managed").assertIsDisplayed()
        ui.onNodeWithTag("locked").assertIsOn().assertIsNotEnabled()
        ui.onNodeWithText("Peers").assertIsDisplayed()
        ui.onNodeWithText("2").assertIsDisplayed()
    }

    fun fixedPeriods() {
        val period = mutableStateOf(60)
        render {
            OzeroBackground(OzeroBackgroundState.Connecting, animate = true, colors = LakeColors()) {
                TrafficCard(
                    "0", "0", "00:00", "0", "0", listOf(0f to 0f, 0f to 0f),
                    period.value, { it.toString() }, compact = true, modifier = Modifier.testTag("traffic"),
                ) { modifier ->
                    TrafficPeriods(
                        listOf(30, 60), period.value, { "$it s" }, { period.value = it },
                        modifier = modifier, scroll = { it },
                    )
                }
            }
        }
        ui.onNodeWithTag("traffic").assertIsDisplayed()
        ui.onNodeWithText("60 s").assertIsSelected()
        ui.onNodeWithText("30 s").performClick().assertIsSelected()
    }

    fun masqueCancel() {
        var opened = 0
        render {
            MasqueSettingsContent(
                masqueLabels, false, true, false, false, null, MasqueChoice.AUTO, false,
                { error("Cancelled") }, {}, {}, {}, modifier = Modifier.testTag("masque"),
                scrollState = rememberScrollState(), openTerms = { opened++ },
            )
        }
        ui.onNodeWithText("Register").performClick()
        ui.onNodeWithText("Terms").performClick()
        assertEquals(1, opened)
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText("Accept").assertDoesNotExist()
        ui.onNodeWithText("Register").assertIsEnabled()
    }

    fun operaSaveError() {
        render {
            OperaSettingsContent(
                operaLabels, false, "all", "fast", "manual", false, false,
                listOf(OperaServerItem("FI", "Helsinki", "192.0.2.1", "manual", null)),
                {}, {}, {}, {}, {}, modifier = Modifier.testTag("opera"), saveError = "Save failed",
                scrollState = rememberScrollState(),
            )
        }
        ui.onNodeWithText("Save failed").assertIsDisplayed()
        ui.onNodeWithText("Helsinki").assertIsSelected()
        ui.onNodeWithText("Automatic").assertIsNotSelected()
    }

    fun priorityMoves() {
        val moves = mutableListOf<Pair<String, Int>>()
        render {
            AutoPriorityRows(
                listOf("A", "B", "C"), { it }, { it }, { item, delta -> moves += item to delta },
                null, "Order", "Up", "Down", visible = { it != "B" },
            )
        }
        ui.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_ITEM_PREFIX + "B").assertDoesNotExist()
        ui.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + "A").assertIsNotEnabled()
        ui.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + "C").assertIsNotEnabled()
        ui.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + "A").performClick()
        ui.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + "C").performClick()
        assertEquals(listOf("A" to 1, "C" to -1), moves)
    }

    fun trafficResize(draw: () -> Unit) {
        val width = mutableStateOf(340.dp)
        val large = mutableStateOf(false)
        val history = mutableStateOf(listOf(1f to 2f))
        val options = listOf(30, 60)
        val selected = mutableStateOf(30)
        render {
            val scale = if (large.value) 1.4f else 1f
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                Box(Modifier.width(width.value)) {
                    OzeroBackground(OzeroBackgroundState.Connected, animate = large.value) {
                        TrafficCard(
                            "1", "2", "00:01", "3", "4", history.value, selected.value,
                            { it.toString() }, compact = false,
                        ) {
                            TrafficPeriods(options, selected.value, { "$it s" }, { selected.value = it })
                        }
                    }
                }
            }
        }
        ui.onNodeWithText("60 s").performClick().assertIsSelected()
        draw()
        width.value = 300.dp
        ui.onNodeWithText("60 s").assertIsSelected()
        large.value = true
        history.value = listOf(1f to 2f, 3f to 4f)
        ui.onNodeWithText("60 s").assertIsSelected()
        draw()
    }
}
