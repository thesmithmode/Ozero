package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.settings.EngineSettingsLink
import ru.ozero.app.ui.settings.EngineSettingsList
import ru.ozero.app.ui.settings.LanguageList
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w440dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedEngineHostTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun singboxBatchProgressHandlesAnUnknownTotalAndAChangingQueue() {
        var state by mutableStateOf(
            SingboxAdvancedActionState(
                showProbe = false,
                canEdit = false,
                running = true,
                cleanupPending = false,
                total = 0,
                pending = 2,
                error = null,
                canRefresh = false,
            ),
        )
        var stops = 0
        rule.setContent {
            OzeroTheme {
                androidx.compose.foundation.layout.Column {
                    SingboxAdvancedActions(
                        state = state,
                        labels = SingboxAdvancedActionLabels("Batch", "Probe", "Stop", "Retry", "Refresh"),
                        colors = ButtonDefaults.outlinedButtonColors(),
                        onProbe = { error("Probe already active") },
                        onStop = { stops++ },
                        onRefresh = { error("Refresh unavailable") },
                    )
                }
            }
        }
        rule.onNodeWithText("0 / 0").assertDoesNotExist()
        rule.onNodeWithTag("singbox_adv_refresh_all").assertIsNotEnabled()
        rule.runOnIdle { state = state.copy(total = 1) }
        rule.onNodeWithText("0 / 1").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(total = 4, pending = 1) }
        rule.onNodeWithText("3 / 4").assertIsDisplayed()
        rule.onNodeWithText("Stop").performClick()
        rule.runOnIdle { state = state.copy(running = false, cleanupPending = true, error = "Timed out") }
        rule.onNodeWithText("3 / 4").assertDoesNotExist()
        rule.onNodeWithText("Timed out").assertIsDisplayed()
        rule.onNodeWithText("Retry").performClick()
        assertEquals(2, stops)
    }

    @Test
    fun locationListRestoresHostScrollPositionAndKeepsControlsWhenBalanceChanges() {
        var balance by mutableStateOf("Pending")
        rule.setContent {
            OzeroTheme {
                UrnetworkLocationScreen(
                    balance = { Text(balance) },
                    settings = { Text("Location preferences") },
                    locations = { items(100) { Text("Location $it") } },
                    listState = rememberLazyListState(initialFirstVisibleItemIndex = 40),
                    contentPadding = PaddingValues(8.dp),
                    modifier = Modifier.testTag("locations"),
                )
            }
        }
        rule.onNodeWithText("Location 38").assertIsDisplayed()
        rule.onNodeWithText("Pending").assertDoesNotExist()
        rule.runOnIdle { balance = "Balance loaded" }
        rule.onNodeWithText("Location 38").assertIsDisplayed()
        rule.onNodeWithTag("locations").performScrollToIndex(0)
        rule.onNodeWithText("Balance loaded").assertIsDisplayed()
        rule.onNodeWithText("Location preferences").assertIsDisplayed()
        rule.onNodeWithText("Location 0").assertIsDisplayed()
    }

    @Test
    fun disconnectedLocationHostShowsSettingsWithoutAnOptionalBanner() {
        rule.setContent {
            OzeroTheme {
                UrnetworkDisconnectedContent(
                    balance = { Text("Balance unavailable") },
                    connectFirst = { Text("Connect to load locations") },
                    settings = {
                        UrnetworkSettingsCard(
                            traffic = { UrnetworkSharedTrafficRow("Traffic", { Text("No samples") }) },
                            mode = { Text("Mode") },
                            checkIp = { Text("Check address") },
                        )
                    },
                )
            }
        }
        listOf("Balance unavailable", "Connect to load locations", "No samples", "Mode", "Check address").forEach {
            rule.onNodeWithText(it).assertIsDisplayed()
        }
        rule.onNodeWithText("›").assertDoesNotExist()
    }

    @Test
    fun singboxListReplacesProbeStatusWithoutReplacingTheCurrentProfile() {
        var result by mutableStateOf("Checking")
        rule.setContent {
            OzeroTheme {
                SingboxSettingsContent(
                    autoSelection = {
                        SingboxAutoSelectionRow(false, true, "Automatic", "Pick a server", extraStatus = {
                            Text("Manual selection")
                        })
                    },
                    chain = { Text("Chain") },
                    groups = {
                        item {
                            SingboxProfileSelectionRow(true, true, "My profile", "") { Text(result) }
                        }
                    },
                    listState = rememberLazyListState(),
                    contentPadding = PaddingValues(12.dp),
                    itemSpacing = 4.dp,
                )
            }
        }
        rule.onNodeWithText("Manual selection").assertIsDisplayed()
        rule.onNodeWithText("Checking").assertIsDisplayed()
        rule.runOnIdle { result = "42 ms" }
        rule.onNodeWithText("Checking").assertDoesNotExist()
        rule.onNodeWithText("42 ms").assertIsDisplayed()
        rule.onNodeWithText("My profile").assertIsDisplayed()
        rule.onNodeWithText("Chain").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w720dp-h1100dp")
    fun lockedSubscriptionNameStaysUntouchedWhenCorrectingAnInvalidUrl() {
        var editing by mutableStateOf(false)
        var url by mutableStateOf("bad")
        var saved: String? = null
        rule.setContent {
            OzeroTheme {
                Button(onClick = { editing = true }) { Text("Open subscription") }
                if (!editing) return@OzeroTheme
                val valid = url.startsWith("https://")
                SingboxSubscriptionEditorDialog(
                    name = "Pinned",
                    url = url,
                    labels = SingboxSubscriptionFieldLabels("Name", "URL"),
                    title = "Edit subscription",
                    confirmLabel = "Save",
                    cancelLabel = "Cancel",
                    error = if (valid) null else "Invalid URL",
                    onNameChanged = { error("Locked name") },
                    onUrlChanged = { url = it },
                    onConfirm = { saved = url },
                    onDismiss = {},
                    confirmEnabled = valid,
                    nameEnabled = false,
                    urlEnabled = true,
                )
            }
        }
        rule.onNodeWithText("Open subscription").performClick()
        rule.onNodeWithTag("singbox_add_group_name").assertIsNotEnabled()
        rule.onNodeWithTag("singbox_add_group_confirm").assertIsNotEnabled()
        rule.onNodeWithTag("singbox_add_group_url").performTextReplacement("https://example.org/list")
        rule.onNodeWithText("Invalid URL").assertDoesNotExist()
        rule.onNodeWithTag("singbox_add_group_confirm").assertIsEnabled().performClick()
        assertEquals("https://example.org/list", saved)
    }

    @Test
    fun operaRetryRestoresServerSelectionAndCanReturnToAutomaticMode() {
        var failed by mutableStateOf(true)
        var address by mutableStateOf<String?>(null)
        val labels = OperaLabels(
            "Summary", "Auto mode", "Region", "Selection", "Automatic", "Servers", "Checking",
            "Failed", "Retry", "Empty", listOf("eu" to "Europe"), listOf("fast" to "Fastest"), "Manual",
        )
        rule.setContent {
            OzeroTheme {
                OperaSettingsContent(
                    labels = labels,
                    autoEnabled = true,
                    region = "eu",
                    selection = "fast",
                    serverAddress = address,
                    loading = false,
                    failed = failed,
                    servers = if (failed) emptyList() else listOf(OperaServerItem("DE", "Berlin", "192.0.2.5", "de")),
                    onAuto = {},
                    onRegion = {},
                    onSelection = {},
                    onAddress = { address = it },
                    onRetry = { failed = false },
                    scrollState = rememberScrollState(),
                )
            }
        }
        rule.onNodeWithText("Retry").performScrollTo().performClick()
        rule.onNodeWithText("Failed").assertDoesNotExist()
        rule.onNodeWithText("Berlin").performScrollTo().performClick()
        rule.onNodeWithText("Manual").assertExists()
        rule.onNodeWithText("Fastest").assertDoesNotExist()
        rule.onNodeWithText("Automatic").performScrollTo().performClick().assertIsSelected()
        rule.onNodeWithText("Fastest").assertIsSelected()
        rule.onNodeWithText("Manual").assertDoesNotExist()
    }

    @Test
    fun maskedTokenEditorRequiresANonBlankDraftAndLocksDuringSave() {
        var editing by mutableStateOf(false)
        var saving by mutableStateOf(false)
        var draft by mutableStateOf("")
        var saved: String? = null
        rule.setContent {
            OzeroTheme {
                FptnTokenCard(
                    tokenDraft = draft,
                    error = null,
                    labels = FptnTokenLabels("Key", "Provider key", "Token", "Save", "Edit", "Help"),
                    tokenEditing = editing,
                    tokenSaving = saving,
                    onDraftChange = { draft = it },
                    onEdit = { editing = true },
                    onSave = {
                        saving = true
                        saved = draft
                    },
                    maskDraft = true,
                )
            }
        }
        rule.onNodeWithTag("fptn_token_field").assertIsNotEnabled()
        rule.onNodeWithTag("fptn_token_edit").performClick()
        rule.onNodeWithTag("fptn_token_field").performTextReplacement("  ")
        rule.onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        rule.onNodeWithTag("fptn_token_field").performTextReplacement("test-draft")
        rule.onNodeWithTag("fptn_token_save").assertIsEnabled().performClick().assertIsNotEnabled()
        rule.onNodeWithTag("fptn_token_field").assertIsNotEnabled()
        assertEquals("test-draft", saved)
        rule.runOnIdle {
            saving = false
            editing = false
        }
        rule.onNodeWithTag("fptn_token_edit").assertIsEnabled()
        rule.onNodeWithTag("fptn_token_save").assertDoesNotExist()
    }

    @Test
    fun manualOnlyServerListShowsDetailsAndPreservesTheServerId() {
        var selected by mutableStateOf(false)
        assertEquals("", fptnCountryFlag("Z!"))
        assertEquals("", fptnCountryFlag("A["))
        rule.setContent {
            OzeroTheme {
                FptnServerChoices(
                    "Automatic", false, null,
                    listOf(
                        FptnServerChoice("id", "Server", "", selected, "server-id", "Low latency") {
                            selected = true
                        },
                    ),
                )
            }
        }
        rule.onNodeWithText("Automatic").assertDoesNotExist()
        rule.onNodeWithText("Low latency").assertIsDisplayed()
        rule.onNodeWithTag("server-id").performClick().assertIsSelected()
    }

    @Test
    fun transportSelectionDoesNotApplyUntilTheHostAllowsSaving() {
        var allowed by mutableStateOf(false)
        var saved by mutableStateOf(WarpMasqueChoice.WARP)
        val applied = mutableListOf<WarpMasqueChoice>()
        rule.setContent {
            OzeroTheme {
                WarpMasqueSettingsContent(
                    savedChoice = saved,
                    applyLabel = "Apply",
                    applyAllowed = allowed,
                    onApply = {
                        applied += it
                        saved = it
                    },
                    controlsSuffix = { Text("Transport preference") },
                    warp = { controls -> controls() },
                    masque = { controls -> controls() },
                )
            }
        }
        rule.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        rule.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        rule.runOnIdle {
            assertEquals(emptyList<WarpMasqueChoice>(), applied)
            allowed = true
        }
        rule.onNodeWithTag("warp_transport_apply").performClick().assertIsNotEnabled()
        rule.onNodeWithText("Transport preference").assertIsDisplayed()
        assertEquals(listOf(WarpMasqueChoice.MASQUE), applied)
    }

    @Test
    fun customLanguageRowsReturnToTheSystemLocale() {
        var current by mutableStateOf<String?>("fr")
        rule.setContent {
            OzeroTheme {
                LanguageList(
                    locales = listOf(null to "System", "fr" to "French"),
                    currentTag = current,
                    onSelect = { current = it },
                    rowTag = { it ?: "default" },
                    leadingContent = { Text("Choose language") },
                )
            }
        }
        rule.onNodeWithText("Choose language").assertIsDisplayed()
        rule.onNodeWithTag("fr").assertIsSelected()
        rule.onNodeWithTag("default").performClick().assertIsSelected()
        rule.runOnIdle { assertEquals(null, current) }
    }

    @Test
    fun unmaskedTokenDraftAcceptsExplicitClearingAndDisplaysValidationErrors() {
        var token by mutableStateOf("sample")
        var validationError by mutableStateOf<String?>(null)
        var saved: String? = null
        rule.setContent {
            OzeroTheme {
                FptnTokenCard(
                    tokenDraft = token,
                    error = validationError,
                    labels = FptnTokenLabels("Key", "Provider key", "Token", "Save", "Edit", "Help"),
                    tokenEditing = true,
                    tokenSaving = false,
                    onDraftChange = { token = it },
                    onEdit = { error("Already editing") },
                    onSave = {
                        saved = token
                        validationError = if (token.isEmpty()) "Missing token" else null
                    },
                )
            }
        }
        val field = rule.onNodeWithTag("fptn_token_field")
        field.assertIsEnabled().performTextReplacement("")
        rule.onNodeWithTag("fptn_token_save").assertIsEnabled().performClick()
        rule.onNodeWithText("Missing token").assertIsDisplayed()
        assertEquals("", saved)
        field.performTextReplacement("corrected")
        rule.onNodeWithTag("fptn_token_save").performClick()
        rule.onNodeWithText("Missing token").assertDoesNotExist()
        assertEquals("corrected", saved)
    }

    @Test
    fun warpHeaderRemovesTheInfoActionWhenHelpIsUnavailable() {
        var available by mutableStateOf(true)
        var opened = 0
        rule.setContent {
            OzeroTheme {
                WarpHeader("WARP", "Back", "Info", {}, if (available) ({ opened++ }) else null)
            }
        }
        rule.onNodeWithTag("warp_info_button").assertIsDisplayed().performClick()
        rule.runOnIdle { available = false }
        rule.onNodeWithTag("warp_info_button").assertDoesNotExist()
        assertEquals(1, opened)
    }

    @Test
    fun exhaustedBalanceRetainsAllThreeLegendsAfterTheLastByteIsUsed() {
        var remaining by mutableStateOf(1L)
        rule.setContent {
            OzeroTheme {
                UrnetworkTrafficProgressBar(8L - remaining, 2L, remaining, 10L, "Used", "Pending", "Left $remaining")
            }
        }
        rule.onNodeWithText("Left 1").assertIsDisplayed()
        rule.runOnIdle { remaining = 0L }
        rule.onNodeWithText("Used").assertIsDisplayed()
        rule.onNodeWithText("Pending").assertIsDisplayed()
        rule.onNodeWithText("Left 0").assertIsDisplayed()
    }

    @Test
    fun largeGfVpnCountryKeepsServerIdentityAndRespectsTheDisabledState() {
        val choices = List(80) { "id-$it" to "Server $it" }
        val country = gfVpnCountryItems(listOf("DE" to choices)).single()
        var selected by mutableStateOf("DE")
        var enabled by mutableStateOf(true)
        rule.setContent {
            val state = GfVpnCountrySelectionState(
                country = country,
                label = { "Germany" },
                selected = true,
                selection = selected,
                enabled = enabled,
                serverLabel = { "Server" },
                anyLabel = { "Automatic" },
                dropdownLimit = 20,
            )
            OzeroTheme {
                LazyColumn(Modifier.testTag("countries")) {
                    gfVpnCountrySelectionItems(
                        state,
                        GfVpnCountrySelectionActions(
                            onSelectCountry = { selected = it },
                            onSelectServer = { selected = it },
                            choiceModifier = { Modifier.testTag(it) },
                        ),
                    )
                }
            }
        }
        rule.onNodeWithText("Server").assertIsDisplayed()
        rule.onNodeWithTag("countries").performScrollToIndex(81)
        rule.onNodeWithTag("id-79").performClick().assertIsSelected()
        rule.runOnIdle {
            assertEquals("id-79", selected)
            enabled = false
        }
        rule.onNodeWithTag("id-79").assertIsNotEnabled().assertIsSelected()
    }

    @Test
    fun combinedTransportSettingsKeepOneEntryAndOpenTheWarpHost() {
        val opened = mutableListOf<String>()
        fun entry(name: String) = EngineSettingsLink(name, "") { opened += name }
        var standalone by mutableStateOf(false)
        rule.setContent {
            OzeroTheme {
                Column {
                    EngineSettingsList(
                        byeDpi = entry("ByeDPI"),
                        urnetwork = entry("URnetwork"),
                        warp = entry("WARP"),
                        masque = if (standalone) entry("MASQUE") else null,
                        fptn = entry("FPTN"),
                        singbox = entry("Sing-box"),
                        opera = entry("Opera"),
                        gfVpn = entry("gfVPN"),
                    )
                }
            }
        }
        rule.onNodeWithTag("settings_masque_row").assertDoesNotExist()
        rule.onNodeWithTag("settings_warp_row").assertIsDisplayed().performClick()
        rule.runOnIdle { standalone = true }
        rule.onNodeWithTag("settings_masque_row").assertIsDisplayed().performClick()
        assertEquals(listOf("WARP", "MASQUE"), opened)
    }
}
