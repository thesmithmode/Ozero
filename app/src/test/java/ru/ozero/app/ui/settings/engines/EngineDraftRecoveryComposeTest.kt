package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.FptnToken
import ru.ozero.enginemasterdns.deploy.MasterDnsDeployState
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.ByeDpiUiSettings.DesyncMethod
import java.io.IOException
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1300dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineDraftRecoveryComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun tag(name: String) = rule.onNodeWithTag(name)
    private fun click(name: String) = tag(name).performScrollTo().performClick()
    private fun edit(name: String, value: String) = tag(name).performScrollTo().performTextReplacement(value)
    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    @Test
    fun serverSheetReflectsAutomaticAndMissingSelectionsAndClosesWhenTokenDisappears() {
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        val data = requireNotNull(FptnToken.parse(token()))
        val server = data.servers.single().copy(countryCode = "unknown")
        val initial = FptnSettingsUiState(savedToken = token(), tokenData = data.copy(servers = listOf(server)))
        val state = MutableStateFlow(initial)
        every { model.uiState } returns state
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        click("fptn_server_list")
        tag("fptn_server_auto").assertIsSelected()
        tag("fptn_server_Sample").assertIsNotSelected().performClick()
        verify(exactly = 1) { model.onServerSelect("Sample") }
        rule.runOnIdle { state.value = initial.copy(autoSelect = false) }
        tag("fptn_server_list").assertTextContains(rule.activity.getString(R.string.fptn_server_auto))
        click("fptn_server_list")
        tag("fptn_server_auto").assertIsNotSelected()
        tag("fptn_server_Sample").assertIsNotSelected()
        rule.runOnIdle { state.value = FptnSettingsUiState() }
        tag("fptn_server_auto").assertDoesNotExist()
        tag("fptn_server_Sample").assertDoesNotExist()
        text(R.string.fptn_no_token).assertExists()
        verify(exactly = 0) { model.onAutoSelect() }
    }

    @Test
    fun removalRequiresNonblankLoginAndFallsBackToDefaultPort() {
        val model = mockk<MasterDnsSettingsViewModel>(relaxed = true)
        val done = MasterDnsSettingsState(serverIp = "node.example", deployState = MasterDnsDeployState.Done("config"))
        every { model.state } returns MutableStateFlow(done)
        rule.setContent { OzeroTheme { MasterDnsSettingsScreen(onBack = {}, viewModel = model) } }
        val fields = rule.onAllNodes(hasSetTextAction())
        val remove = text(R.string.masterdns_remove_button)
        fields[2].performTextReplacement("   ")
        remove.assertIsNotEnabled()
        fields[1].performTextReplacement("")
        fields[2].performTextReplacement("operator")
        fields[3].performTextReplacement("sample")
        remove.assertIsEnabled().performScrollTo().performClick()
        verify(exactly = 1) {
            model.onUndeployClick("node.example", 22, "operator", match { it.contentEquals("sample".toCharArray()) })
        }
        fields[3].assertTextContains("")
    }

    @Test
    fun methodChangesKeepIndependentDraftsAndFilterNumericFields() {
        val initial = ByeDpiUiSettings(desyncMethod = DesyncMethod.NONE, tlsRecordSplit = false)
        val state = mutableStateOf(initial)
        rule.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ByeDpiUiModeSection(state.value) { state.value = it }
                }
            }
        }
        tag("byedpi_ui_split_position").assertDoesNotExist()
        click("byedpi_ui_method_FAKE")
        tag("byedpi_ui_method_FAKE").assertIsNotEnabled()
        edit("byedpi_ui_split_position", "x1-2")
        rule.runOnIdle { assertEquals(12, state.value.splitPosition) }
        edit("byedpi_ui_split_position", "-1x-2")
        edit("byedpi_ui_fake_ttl", "-8x4")
        edit("byedpi_ui_fake_offset", "999999999999")
        edit("byedpi_ui_fake_sni", "sample.example")
        val fake = initial.copy(
            desyncMethod = DesyncMethod.FAKE,
            splitPosition = -12,
            fakeTtl = 84,
            fakeOffset = 0,
            fakeSni = "sample.example",
        )
        rule.runOnIdle { assertEquals(fake, state.value) }
        click("byedpi_ui_method_OOB")
        tag("byedpi_ui_fake_sni").assertDoesNotExist()
        edit("byedpi_ui_oob_char", "xy")
        click("byedpi_ui_method_DISOOB")
        tag("byedpi_ui_oob_char").assertTextContains("x")
        click("byedpi_ui_method_FAKE")
        tag("byedpi_ui_fake_sni").assertTextContains("sample.example")
        tag("byedpi_ui_oob_char").assertDoesNotExist()
        click("byedpi_ui_tls_record_split")
        edit("byedpi_ui_tls_record_position", "-7")
        click("byedpi_ui_tls_record_at_sni")
        click("byedpi_ui_tls_record_split")
        tag("byedpi_ui_tls_record_position").assertDoesNotExist()
        val expected = fake.copy(
            oobChar = "x",
            tlsRecordSplitPosition = -7,
            tlsRecordSplitAtSni = !fake.tlsRecordSplitAtSni,
        )
        rule.runOnIdle { assertEquals(expected, state.value) }
    }

    private fun token(): String {
        val json =
            """{"username":"fixture","password":"test","servers":[""" +
                """{"name":"Sample","host":"node.example","port":443}]}"""
        return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray())
    }

    @Test
    fun invalidTokenThenCancelledWriteCanRetryWithoutLosingDraft() {
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        val token = token()
        val state = MutableStateFlow(FptnSettingsUiState())
        every { model.uiState } returns state
        val write = CompletableDeferred<Unit>()
        coEvery { model.onTokenSave(token) } coAnswers { write.await() }
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        edit("fptn_token_field", "bad token")
        click("fptn_token_save")
        text(R.string.fptn_token_invalid).assertExists()
        coVerify(exactly = 0) { model.onTokenSave(any()) }
        edit("fptn_token_field", "  $token  ")
        text(R.string.fptn_token_invalid).assertDoesNotExist()
        click("fptn_token_save")
        tag("fptn_token_save").assertIsNotEnabled()
        rule.runOnIdle { write.cancel(CancellationException("cancelled")) }
        tag("fptn_token_save").assertIsEnabled()
        text(R.string.fptn_token_save_error).assertDoesNotExist()
        coEvery { model.onTokenSave(token) } returns Unit
        click("fptn_token_save")
        text(R.string.fptn_token_saved).assertExists()
        tag("fptn_token_edit").assertExists()
        coVerify(exactly = 2) { model.onTokenSave(token) }
        state.value = FptnSettingsUiState(
            savedToken = token,
            tokenData = requireNotNull(FptnToken.parse(token)),
            selectedServerName = "Sample",
            autoSelect = false,
        )
        click("fptn_server_list")
        tag("fptn_server_auto").performClick()
        verify(exactly = 1) { model.onAutoSelect() }
        click("fptn_token_edit")
        tag("fptn_token_field").assertTextContains(token)
    }

    @Test
    fun writeFailureKeepsTokenEditableAndShowsError() {
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        every { model.uiState } returns MutableStateFlow(FptnSettingsUiState())
        coEvery { model.onTokenSave(any()) } throws IOException("disk full")
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        edit("fptn_token_field", token())
        click("fptn_token_save")
        text(R.string.fptn_token_save_error).assertExists()
        tag("fptn_token_edit").assertDoesNotExist()
        rule.mainClock.advanceTimeBy(6000)
        tag("fptn_token_save").assertIsEnabled()
        tag("fptn_token_field").assertTextContains(token())
    }

    @Test
    fun bypassSheetSelectsVariantsAndCommitsOnlyNonblankTrimmedDomain() {
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(FptnSettingsUiState(bypassMethod = FptnBypassMethod.OBFUSCATION))
        every { model.uiState } returns state
        every { model.onBypassMethodChange(any()) } answers {
            state.value = state.value.copy(bypassMethod = firstArg())
        }
        every { model.onSniDomainChange(any()) } answers { state.value = state.value.copy(sniDomain = firstArg()) }
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        click("fptn_bypass_card")
        tag("fptn_sni_field").assertDoesNotExist()
        click("fptn_bypass_reality")
        rule.runOnIdle { assertEquals(FptnBypassMethod.DEFAULT_REALITY, state.value.bypassMethod) }
        click("fptn_bypass_reality")
        verify(exactly = 1) { model.onBypassMethodChange(FptnBypassMethod.DEFAULT_REALITY) }
        FptnBypassMethod.REALITY_METHODS.forEach { method ->
            val name = "fptn_bypass_reality_${method.name.lowercase()}"
            click(name)
            tag(name).assertIsSelected()
            assertEquals(method, state.value.bypassMethod)
        }
        click("fptn_bypass_obfuscation")
        tag("fptn_bypass_obfuscation").assertIsSelected()
        click("fptn_bypass_sni")
        edit("fptn_sni_field", "   ")
        click("fptn_sni_save")
        verify(exactly = 0) { model.onSniDomainChange(any()) }
        edit("fptn_sni_field", "  sample.example  ")
        click("fptn_sni_save")
        verify(exactly = 1) { model.onSniDomainChange("sample.example") }
        click("fptn_sni_reset")
        tag("fptn_sni_field").assertTextContains(FptnConfig.DEFAULT_SNI_DOMAIN)
        verify(exactly = 1) { model.onSniDomainChange(FptnConfig.DEFAULT_SNI_DOMAIN) }
        click("fptn_close")
        tag("fptn_sni_field").assertDoesNotExist()
    }

    @Test
    fun deploymentRestoresServerFieldsAndClearsPasswordAfterSubmission() {
        val model = mockk<MasterDnsSettingsViewModel>(relaxed = true)
        val flow = MutableStateFlow(MasterDnsSettingsState(serverPort = 2222))
        every { model.state } returns flow
        val restoration = StateRestorationTester(rule)
        restoration.setContent { OzeroTheme { MasterDnsSettingsScreen(onBack = {}, viewModel = model) } }
        val fields = rule.onAllNodes(hasSetTextAction())
        text(R.string.masterdns_deploy_button).assertIsNotEnabled()
        fields[0].performTextReplacement("node.example")
        fields[1].performTextReplacement("")
        fields[2].performTextReplacement("operator")
        restoration.emulateSavedInstanceStateRestore()
        fields[0].assertTextContains("node.example")
        fields[2].assertTextContains("operator")
        fields[3].performTextReplacement("sample")
        text(R.string.masterdns_deploy_button).performClick()
        verify(exactly = 1) {
            model.onDeployClick("node.example", 22, "operator", match { it.contentEquals("sample".toCharArray()) })
        }
        fields[3].assertTextContains("")
        flow.value = flow.value.copy(
            deployState = MasterDnsDeployState.Connecting,
            deployLog = (1..13).map { "line $it" },
        )
        listOf(
            R.string.masterdns_deploy_host_label,
            R.string.masterdns_deploy_port_label,
            R.string.masterdns_deploy_login_label,
            R.string.masterdns_deploy_password_label,
        ).forEach { text(it).assertIsNotEnabled() }
        rule.onNodeWithText("line 3").assertDoesNotExist()
        (4..13).forEach { rule.onNodeWithText("line $it").assertExists() }
        flow.value = flow.value.copy(deployState = MasterDnsDeployState.AmneziaDnsConflict("udp", "0.0.0.0:53"))
        text(R.string.masterdns_amnezia_dns_conflict_cancel).performClick()
        verify(exactly = 1) { model.onAmneziaDnsConflictCancel() }
        verify(exactly = 0) { model.onAmneziaDnsRemoveAndContinue() }
    }

    @Test
    fun deploymentFailureMessagesAreReplacedAndRetryResetsError() {
        val model = mockk<MasterDnsSettingsViewModel>(relaxed = true)
        val flow = MutableStateFlow(MasterDnsSettingsState(serverIp = "node.example"))
        every { model.state } returns flow
        every { model.onDeployReset() } answers { flow.value = MasterDnsSettingsState(serverIp = "node.example") }
        rule.setContent { OzeroTheme { MasterDnsSettingsScreen(onBack = {}, viewModel = model) } }
        val failures = mapOf(
            "insufficient_resources" to R.string.masterdns_deploy_error_resources,
            "docker_install_failed" to R.string.masterdns_deploy_error_docker,
            "dpkg_locked" to R.string.masterdns_deploy_error_dpkg_locked,
            "build_failed" to R.string.masterdns_deploy_error_build,
            "run_failed" to R.string.masterdns_deploy_error_run,
            "key_extraction_failed" to R.string.masterdns_deploy_error_key,
            "amnezia_dns_cancelled" to R.string.masterdns_deploy_error_amnezia_dns_cancelled,
            "amnezia_dns_remove_failed" to R.string.masterdns_deploy_error_amnezia_dns_remove_failed,
            "sudo_not_installed" to R.string.masterdns_deploy_error_sudo_not_installed,
            "sudo_pwd_required" to R.string.masterdns_deploy_error_sudo_pwd_required,
            "sudo_not_allowed" to R.string.masterdns_deploy_error_sudo_not_allowed,
            "sudo_no_home" to R.string.masterdns_deploy_error_sudo_no_home,
            "sudo_not_in_group" to R.string.masterdns_deploy_error_sudo_not_in_group,
            "build_failed/bin_missing|details" to R.string.masterdns_deploy_error_build_bin_missing,
            "connection_failed" to R.string.masterdns_deploy_error_connection,
            "remove_failed" to R.string.masterdns_deploy_error_remove,
            "unexpected_error" to R.string.masterdns_deploy_error_unexpected,
        )
        failures.forEach { (code, resource) ->
            flow.value = flow.value.copy(deployState = MasterDnsDeployState.Error(code))
            text(resource).assertExists()
        }
        flow.value = flow.value.copy(deployState = MasterDnsDeployState.Error("port_53_busy|udp 53"))
        rule.onNodeWithText(
            rule.activity.getString(R.string.masterdns_deploy_error_port_busy_details, "udp 53"),
        ).assertExists()
        flow.value = flow.value.copy(deployState = MasterDnsDeployState.Error("unknown code"))
        rule.onNodeWithText(
            rule.activity.getString(R.string.masterdns_deploy_error_generic, "unknown code"),
        ).assertExists()
        text(R.string.masterdns_deploy_retry_button).performClick()
        text(R.string.masterdns_deploy_retry_button).assertDoesNotExist()
        text(R.string.masterdns_deploy_button).assertIsEnabled()
        verify(exactly = 1) { model.onDeployReset() }
    }

    @Test
    fun proxyProtocolAndHeaderEditsSurviveDisablingAndRestoringSplitControls() {
        val initial = ByeDpiUiSettings(desyncMethod = DesyncMethod.SPLIT)
        val state = mutableStateOf(initial)
        rule.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ByeDpiUiModeSection(state.value) { state.value = it }
                }
            }
        }
        edit("byedpi_ui_max_connections", "1a28")
        edit("byedpi_ui_buffer_size", "8192")
        edit("byedpi_ui_default_ttl", "-41")
        edit("byedpi_ui_udp_fake_count", "3")
        val numbers = initial.copy(maxConnections = 128, bufferSize = 8192, defaultTtl = 41, udpFakeCount = 3)
        rule.runOnIdle { assertEquals(numbers, state.value) }
        click("byedpi_ui_no_domain")
        click("byedpi_ui_tcp_fast_open")
        click("byedpi_ui_split_at_host")
        click("byedpi_ui_drop_sack")
        click("byedpi_ui_desync_http")
        click("byedpi_ui_desync_https")
        click("byedpi_ui_desync_udp")
        click("byedpi_ui_host_mixed")
        click("byedpi_ui_domain_mixed")
        click("byedpi_ui_host_remove_spaces")
        click("byedpi_ui_method_NONE")
        tag("byedpi_ui_split_at_host").assertDoesNotExist()
        tag("byedpi_ui_drop_sack").assertDoesNotExist()
        val disabled = numbers.copy(
            noDomain = true,
            tcpFastOpen = true,
            splitAtHost = true,
            dropSack = !initial.dropSack,
            desyncHttp = false,
            desyncHttps = false,
            desyncUdp = true,
            hostMixedCase = true,
            domainMixedCase = true,
            hostRemoveSpaces = true,
            desyncMethod = DesyncMethod.NONE,
        )
        rule.runOnIdle { assertEquals(disabled, state.value) }
        click("byedpi_ui_method_DISORDER")
        tag("byedpi_ui_fake_sni").assertDoesNotExist()
        tag("byedpi_ui_oob_char").assertDoesNotExist()
        click("byedpi_ui_split_at_host")
        click("byedpi_ui_drop_sack")
        val expected = disabled.copy(
            splitAtHost = false,
            dropSack = initial.dropSack,
            desyncMethod = DesyncMethod.DISORDER,
        )
        rule.runOnIdle { assertEquals(expected, state.value) }
    }
}
