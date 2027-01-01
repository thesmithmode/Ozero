package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.content.Intent
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.AwgPreset
import ru.ozero.enginewarp.AwgPresets
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.enginewarp.DoHProvider
import ru.ozero.enginewarp.EndpointPresets
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpSettingsUiState
import ru.ozero.enginewarp.draftFromSlot

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpProfilesComposeTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val model = mockk<WarpEngineSettingsViewModel>(relaxed = true)
    private val state = MutableStateFlow(WarpSettingsUiState())
    private val cooldown = MutableStateFlow(0L)
    private var draftChanges = 0
    private val primary = WarpConfigSlot(
        id = "primary",
        name = "Primary",
        isActive = true,
        config = WarpConfig(
            privateKey = "private",
            peerPublicKey = "peer",
            peerEndpoint = "primary.example:443",
            interfaceAddressV4 = "192.0.2.1/32",
            interfaceAddressV6 = "2001:db8::1/128",
        ),
    )
    private val reserve = primary.copy(
        id = "reserve",
        name = "Reserve",
        isActive = false,
        config = primary.config.copy(peerEndpoint = "reserve.example:443"),
        endpointList = listOf("reserve.example:443", "alternate.example:443"),
    )
    private val configured = WarpSettingsUiState(slots = listOf(primary, reserve), activeSlotId = primary.id)

    private fun render(initial: WarpSettingsUiState) {
        state.value = initial
        every { model.uiState } returns state
        every { model.cooldownRemainingMs } returns cooldown
        every { model.onEditDraftChange(any()) } answers {
            draftChanges++
            state.value = state.value.copy(editDraft = firstArg())
        }
        compose.setContent {
            OzeroTheme { WarpEngineSettingsScreen(onBack = {}, viewModel = model) }
        }
    }

    private fun update(next: WarpSettingsUiState) {
        compose.runOnIdle { state.value = next }
        if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun tag(value: String) = compose.onNodeWithTag(value)
    private fun text(id: Int) = compose.onNodeWithText(app.getString(id))
    private fun draft() = checkNotNull(state.value.editDraft)

    @Test
    fun `slot actions target the selected row while active state follows the store`() {
        render(configured)
        compose.onNodeWithText(primary.name).assertIsSelected()
        compose.onNodeWithText(reserve.name).assertIsNotSelected().performSemanticsAction(SemanticsActions.OnClick)
        verify(exactly = 1) { model.onSetActive(reserve.id) }
        compose.onNodeWithText(app.getString(R.string.warp_endpoint_count, 2)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.warp_endpoint_count, 0)).assertDoesNotExist()
        val actions = compose.onAllNodes(hasAnyAncestor(hasText(reserve.name)) and hasClickAction())
        actions.assertCountEquals(2)
        actions[0].performClick()
        compose.onNodeWithContentDescription(
            "${app.getString(R.string.saved_strategy_delete)}: ${reserve.name}",
        ).performClick()
        verify { model.onStartEdit(reserve.id) }
        verify { model.onDeleteSlot(reserve.id) }
        verify(exactly = 0) { model.onDeleteSlot(primary.id) }

        update(
            configured.copy(
                slots = listOf(primary.copy(isActive = false), reserve.copy(isActive = true)),
                activeSlotId = reserve.id
            )
        )
        compose.onNodeWithText(primary.name).assertIsNotSelected()
        compose.onNodeWithText(reserve.name).assertIsSelected()
        update(configured.copy(slots = listOf(primary)))
        compose.onNodeWithText(reserve.name).assertDoesNotExist()
        compose.onNodeWithText(primary.config.peerEndpoint).assertIsDisplayed()
    }

    @Test
    fun `empty and configured cards resolve errors and switch between generation and cancellation`() {
        cooldown.value = 65_999L
        render(WarpSettingsUiState(errorMessage = "offline"))
        compose.onNodeWithText("offline").assertIsDisplayed()
        val remaining = compose.onNodeWithText(app.getString(R.string.warp_next_generation_in_fmt, "1:05"))
        remaining.assertIsDisplayed()
        tag("warp_generate_button").performClick()
        verify(exactly = 1) { model.onGenerate() }

        update(
            WarpSettingsUiState(
                isRegistering = true,
                errorMessage = "hidden",
                errorMessageRes = R.string.warp_import_error
            )
        )
        text(R.string.warp_import_error).assertIsDisplayed()
        compose.onNodeWithText("hidden").assertDoesNotExist()
        text(R.string.warp_registering).assertIsDisplayed()
        tag("warp_import_button_empty").assertDoesNotExist()
        tag("warp_cancel_button").performClick()
        verify(exactly = 1) { model.onCancelGenerate() }

        update(configured.copy(errorMessage = "hidden", errorMessageRes = R.string.warp_import_error))
        remaining.assertIsDisplayed()
        text(R.string.warp_import_error).assertIsDisplayed()
        compose.onNodeWithText("hidden").assertDoesNotExist()
        tag("warp_generate_button").performClick()
        verify(exactly = 2) { model.onGenerate() }
        update(
            configured.copy(
                isRegistering = true, progressMirror = "Регистрация устройства", progressCurrent = 2, progressTotal = 5,
            ),
        )
        compose.onNodeWithText(app.getString(R.string.warp_progress_mirror_fmt, "Регистрация устройства"))
            .assertIsDisplayed()
        tag("warp_import_button").assertDoesNotExist()
        remaining.assertDoesNotExist()
        tag("warp_cancel_button").performClick()
        verify(exactly = 2) { model.onCancelGenerate() }
        update(configured.copy(isRegistering = true))
        text(R.string.warp_registering).assertIsDisplayed()

        compose.runOnIdle { cooldown.value = 0L }
        update(configured.copy(errorMessage = "retry later"))
        remaining.assertDoesNotExist()
        compose.onNodeWithText("retry later").assertIsDisplayed()
        tag("warp_import_button").assertIsDisplayed()
        tag("warp_cancel_button").assertDoesNotExist()
    }

    @Test
    fun `import and endpoint checks keep the configured profile while help opens and closes`() {
        render(configured)
        tag("warp_generate_cyberportal_button").assertDoesNotExist()
        tag("warp_cyberportal_consent_dialog").assertDoesNotExist()
        compose.onNodeWithText("cyberportal.workers.dev", substring = true).assertDoesNotExist()
        tag("warp_info_button").performClick()
        text(R.string.warp_info_title).assertIsDisplayed()
        text(R.string.warp_info_intro).assertIsDisplayed()
        tag("warp_info_link_https://ptechgithub.github.io/wg/").assertExists()
        tag("warp_info_link_https://warp-mirrors.vercel.app/").assertExists()
        text(R.string.warp_info_close).performClick()
        text(R.string.warp_info_title).assertDoesNotExist()

        compose.mainClock.autoAdvance = false
        tag("warp_import_success").assertDoesNotExist()
        update(configured.copy(importSuccessCount = 1, isProvingEndpoints = true, provingProgress = "Checking 1/2"))
        compose.mainClock.advanceTimeBy(650)
        tag("warp_import_success").assertExists()
        tag("warp_generate_cyberportal_button").assertDoesNotExist()
        tag("warp_cyberportal_consent_dialog").assertDoesNotExist()
        compose.onNodeWithText("Checking 1/2").assertIsDisplayed()
        compose.onNodeWithText(primary.name).assertIsSelected()
        compose.mainClock.advanceTimeBy(1_600)
        update(configured.copy(importSuccessCount = 1))
        tag("warp_import_success").assertDoesNotExist()
        update(configured.copy(importSuccessCount = 1, errorMessage = "Import failed"))
        compose.onNodeWithText(primary.name).assertIsSelected()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.onNodeWithText("Import failed").assertExists()
        tag("warp_import_success").assertDoesNotExist()
        update(configured.copy(importSuccessCount = 2))
        compose.mainClock.advanceTimeBy(650)
        tag("warp_import_success").assertExists()
        compose.onNodeWithText("Checking 1/2").assertDoesNotExist()
        compose.onNodeWithText(primary.name).assertIsSelected()
        verify(exactly = 0) { model.onSetActive(any()) }
    }

    @Test
    fun `editing a saved profile preserves unrelated fields and routes save despite prior errors`() {
        val original = draftFromSlot(reserve)
        render(configured.copy(editDraft = original, errorMessage = "invalid endpoint"))
        tag("warp_edit_back").assertContentDescriptionEquals(app.getString(R.string.settings_back))
        compose.onNodeWithText("invalid endpoint").assertIsDisplayed()
        tag("warp_generate_button").assertDoesNotExist()
        replace("name", "Renamed")
        replace("priv", "updated")
        replace("pub", "public")
        replace("addr4", "192.0.2.7/32")
        replace("addr6", "2001:db8::7/128")
        replace("mtu", "1350")
        replace("dns", "192.0.2.53")
        replace("endpoint", "replacement.example:443")
        replace("peer_pub", "replacement")
        replace("keepalive", "35")

        assertEquals(
            original.copy(
                name = "Renamed",
                privateKey = "updated",
                publicKey = "public",
                addressV4 = "192.0.2.7/32",
                addressV6 = "2001:db8::7/128",
                mtu = "1350",
                dns = "192.0.2.53",
                endpoint = "replacement.example:443",
                peerPublicKey = "replacement",
                keepalive = "35",
            ),
            draft(),
        )
        update(state.value.copy(errorMessageRes = R.string.warp_import_error))
        text(R.string.warp_import_error).assertExists()
        compose.onNodeWithText("invalid endpoint").assertDoesNotExist()
        text(R.string.warp_edit_save).performClick()
        verify(exactly = 1) { model.onSaveEdit() }
        update(configured)
        tag("warp_edit_name").assertDoesNotExist()
        tag("warp_generate_button").assertIsDisplayed()
    }

    @Test
    fun `preset rows and radio buttons update the same draft without changing the saved slot`() {
        val original = draftFromSlot(primary).copy(dns = "", jc = "", doHProvider = DoHProvider.SYSTEM)
        render(configured.copy(editDraft = original))
        DnsPresets.ALL.take(2).forEachIndexed { index, preset ->
            select(
                "warp_dns_preset_${preset.id}", radio = index == 1,
                label = "${preset.name}\n${preset.servers.joinToString(", ")}",
            )
            assertEquals(preset.servers.joinToString(", "), draft().dns)
        }
        EndpointPresets.ALL.take(2).forEachIndexed { index, preset ->
            select("warp_tweaks_ep_${preset.id}", radio = index == 1, label = "${preset.name}\n${preset.endpoint}")
            assertEquals(preset.endpoint, draft().endpoint)
        }
        listOf(DoHProvider.GOOGLE_8888, DoHProvider.SYSTEM).forEachIndexed { index, provider ->
            select("warp_doh_${provider.name.lowercase()}", radio = index == 1, label = provider.displayName)
            assertEquals(provider, draft().doHProvider)
        }
        assertEquals(primary.id, draft().slotId)
        assertEquals(primary, state.value.slots.first())
        verify(exactly = 0) { model.onSaveEdit() }
    }

    @Test
    fun `custom packet fields are replaced together by each AWG preset`() {
        val original = draftFromSlot(primary)
        render(configured.copy(editDraft = original))
        listOf("jc", "jmin", "jmax", "s1", "s2", "h1", "h2", "h3", "h4").forEachIndexed { index, tag ->
            replace(tag, (index + 101).toString())
        }
        assertEquals(
            original.copy(
                jc = "101", jmin = "102", jmax = "103", s1 = "104", s2 = "105",
                h1 = "106", h2 = "107", h3 = "108", h4 = "109",
            ),
            draft(),
        )
        AwgPresets.CLICKABLE.forEachIndexed { index, preset ->
            val params = preset.params
            select(
                "warp_tweaks_awg_${preset.id}", radio = index % 2 == 1,
                label = presetLabel(preset), expectedRole = null,
            )
            assertEquals(
                original.copy(
                    jc = params.junkPacketCount.toString(),
                    jmin = params.junkPacketMinSize.toString(),
                    jmax = params.junkPacketMaxSize.toString(),
                    s1 = params.initPacketJunkSize.toString(),
                    s2 = params.responsePacketJunkSize.toString(),
                    h1 = params.initPacketMagicHeader.toString(),
                    h2 = params.responsePacketMagicHeader.toString(),
                    h3 = params.cookieReplyMagicHeader.toString(),
                    h4 = params.transportMagicHeader.toString(),
                ),
                draft(),
            )
        }
    }

    @Test
    fun systemBackDiscardsFailedEditBeforeLeavingSettingsAndReopeningRestoresSavedSlot() {
        val saved = draftFromSlot(reserve)
        state.value = configured.copy(editDraft = saved)
        every { model.uiState } returns state
        every { model.cooldownRemainingMs } returns cooldown
        every { model.onEditDraftChange(any()) } answers {
            state.value = state.value.copy(editDraft = firstArg())
        }
        every { model.onEditCancel() } answers { state.value = configured }
        lateinit var dispatcher: OnBackPressedDispatcher
        var exits = 0
        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            OzeroTheme { WarpEngineSettingsScreen(onBack = { exits++ }, viewModel = model) }
        }
        replace("name", "Not persisted")
        replace("endpoint", "")
        text(R.string.warp_edit_save).performClick()
        update(state.value.copy(errorMessageRes = R.string.warp_validation_required_fields))
        text(R.string.warp_validation_required_fields).assertExists()
        assertEquals("", draft().endpoint)
        replace("endpoint", "replacement.example:443")
        text(R.string.warp_edit_save).performClick()
        update(state.value.copy(errorMessageRes = null, errorMessage = "storage unavailable"))
        text(R.string.warp_validation_required_fields).assertDoesNotExist()
        compose.onNodeWithText("storage unavailable").assertExists()
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.onNodeWithText(reserve.name).assertIsNotSelected()
        compose.onNodeWithText(primary.name).assertIsSelected()
        assertEquals(0, exits)
        verify(exactly = 1) { model.onEditCancel() }
        verify(exactly = 2) { model.onSaveEdit() }

        update(configured.copy(editDraft = saved))
        compose.onNodeWithText("storage unavailable").assertDoesNotExist()
        compose.onNodeWithText("Not persisted").assertDoesNotExist()
        compose.onNodeWithText(reserve.name).assertExists()
        assertEquals(reserve.config.peerEndpoint, draft().endpoint)
        verify(exactly = 0) { model.onSetActive(any()) }
    }

    @Test
    fun helpLinksLaunchViewIntentsWithoutClosingHelpOrReplacingProfile() {
        render(configured)
        tag("warp_info_button").performClick()
        for (url in listOf("https://ptechgithub.github.io/wg/", "https://warp-mirrors.vercel.app/")) {
            tag("warp_info_link_$url").performClick()
            compose.runOnIdle {
                val started = checkNotNull(shadowOf(app).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, started.action)
                assertEquals(url, started.dataString)
                assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, started.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            text(R.string.warp_info_title).assertExists()
        }
        text(R.string.warp_info_close).performClick()
        compose.onNodeWithText(primary.name).assertIsSelected()
        verify(exactly = 0) { model.onGenerate() }
    }

    @Test
    fun partialAwgMatchesStayUnselectedAndReselectingPresetRestoresAllJunkSizes() {
        val preset = AwgPresets.CLICKABLE.first()
        val selector = "warp_tweaks_awg_${preset.id}"
        val params = preset.params
        val initial = draftFromSlot(primary).copy(
            jc = params.junkPacketCount.toString(),
            jmin = params.junkPacketMinSize.toString(),
            jmax = params.junkPacketMaxSize.toString(),
        )
        render(configured.copy(editDraft = initial))
        tag(selector).assertIsSelected()
        compose.namedRadioRow(selector, presetLabel(preset), expectedRole = null, activateNative = true)
        val applied = draft()
        replace("s1", "")
        tag(selector).assertIsSelected()
        val before = draftChanges
        compose.namedRadioRow(selector, presetLabel(preset), expectedRole = null, activateNative = true)
        compose.runOnIdle { assertEquals(before + 1, draftChanges) }
        assertEquals(applied, draft())
        for (field in listOf("jmax", "jmin", "jc")) {
            replace(field, "")
            tag(selector).assertIsNotSelected()
            select(selector, radio = false, label = presetLabel(preset), expectedRole = null)
            assertEquals(initial.jc, draft().jc)
            assertEquals(initial.jmin, draft().jmin)
            assertEquals(initial.jmax, draft().jmax)
        }
        verify(exactly = 0) { model.onSaveEdit() }
    }

    private fun replace(field: String, value: String) {
        tag("warp_edit_$field").performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(value)) }
        compose.waitForIdle()
    }

    private fun presetLabel(preset: AwgPreset): String = with(preset.params) {
        "${preset.name}\nJc=$junkPacketCount Jmin=$junkPacketMinSize Jmax=$junkPacketMaxSize"
    }

    private fun select(id: String, radio: Boolean, label: String, expectedRole: Role? = Role.RadioButton) {
        val row = compose.namedRadioRow(id, label, expectedRole)
        val previous = draftChanges
        if (radio) {
            row.tapRadioIndicator()
        } else {
            row.performSemanticsAction(SemanticsActions.OnClick)
        }
        row.assertIsSelected()
        compose.namedRadioRow(id, label, expectedRole)
        compose.runOnIdle { assertEquals(previous + 1, draftChanges) }
    }

    @Test
    fun manualDnsAndEndpointOverridesClearOnlyTheirOwnSelectionUntilExactValuesReturn() {
        val dns = DnsPresets.ALL.last()
        val endpoint = EndpointPresets.ALL.last()
        val saved = draftFromSlot(reserve).copy(
            endpoint = endpoint.endpoint,
            dns = dns.servers.joinToString(", "),
            doHProvider = DoHProvider.GOOGLE_8888,
        )
        val dnsRow = tag("warp_dns_preset_${dns.id}")
        val endpointRow = tag("warp_tweaks_ep_${endpoint.id}")
        render(configured.copy(editDraft = saved))
        dnsRow.assertIsSelected()
        endpointRow.assertIsSelected()
        replace("dns", dns.servers.reversed().joinToString(", "))
        dnsRow.assertIsNotSelected()
        endpointRow.assertIsSelected()
        replace("endpoint", "custom.example:5353")
        endpointRow.assertIsNotSelected()
        replace("dns", saved.dns)
        dnsRow.assertIsSelected()
        endpointRow.assertIsNotSelected()
        assertEquals(saved.copy(endpoint = "custom.example:5353"), draft())
        replace("endpoint", saved.endpoint)
        endpointRow.assertIsSelected()
        assertEquals(saved, draft())
        assertEquals(configured.slots, state.value.slots)
        verify(exactly = 0) { model.onSetActive(any()) }
        verify(exactly = 0) { model.onSaveEdit() }
    }

    @Test
    fun removingTheLastSlotDuringRegistrationRetainsCancellationAndRestoresEmptyImportOnFailure() {
        render(configured.copy(isRegistering = true, progressTotal = 4, progressCurrent = 2, progressMirror = "mirror"))
        val mirror = compose.onNodeWithText(app.getString(R.string.warp_progress_mirror_fmt, "mirror"))
        mirror.assertExists()
        update(state.value.copy(slots = emptyList(), activeSlotId = null))
        mirror.assertExists()
        text(R.string.warp_no_config).assertExists()
        tag("warp_import_button_empty").assertDoesNotExist()
        tag("warp_cancel_button").performClick()
        verify(exactly = 1) { model.onCancelGenerate() }
        update(WarpSettingsUiState(errorMessage = "Registration failed"))
        mirror.assertDoesNotExist()
        compose.onNodeWithText("Registration failed").assertExists()
        tag("warp_cancel_button").assertDoesNotExist()
        tag("warp_import_button_empty").assertExists()
        update(configured)
        compose.onNodeWithText("Registration failed").assertDoesNotExist()
        tag("warp_import_button_empty").assertDoesNotExist()
        tag("warp_import_button").assertExists()
        compose.onNodeWithText(primary.name).assertIsSelected()
    }
}
