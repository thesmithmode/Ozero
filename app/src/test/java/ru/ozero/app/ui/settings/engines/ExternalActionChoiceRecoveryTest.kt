package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.singbox.SingboxAdvancedSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1300dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExternalActionChoiceRecoveryTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    @Test
    fun telegramMissingHandlerAndDeniedLaunchRecoverWithoutReusingAnOldProxyPort() {
        val state = mutableStateOf<TunnelState>(TunnelState.Connected(EngineId.TGWSS, 1080))
        val launches = mutableListOf<Intent>()
        val context = object : ContextWrapper(rule.activity) {
            override fun startActivity(intent: Intent) {
                launches += intent
                when (launches.size) {
                    1 -> throw ActivityNotFoundException()
                    2 -> throw SecurityException()
                }
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                OzeroTheme {
                    TelegramWssSettingsScreen(state.value, TrafficMode.PROXY, {}, {}, {})
                }
            }
        }
        text(R.string.tgwss_open).performClick()
        text(R.string.tgwss_open_failed).assertExists()
        rule.runOnIdle { state.value = TunnelState.Connecting(EngineId.TGWSS) }
        text(R.string.tgwss_open_failed).assertDoesNotExist()
        text(R.string.tgwss_open).assertDoesNotExist()
        rule.runOnIdle { state.value = TunnelState.Connected(EngineId.TGWSS, 2080) }
        text(R.string.tgwss_open_failed).assertDoesNotExist()
        text(R.string.tgwss_open).performClick()
        text(R.string.tgwss_open_failed).assertExists()
        text(R.string.tgwss_open).performClick()
        text(R.string.tgwss_open_failed).assertDoesNotExist()
        assertEquals(3, launches.size)
        launches.zip(listOf(1080, 2080, 2080)).forEach { (intent, port) ->
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("tg://socks?server=127.0.0.1&port=$port", intent.dataString)
        }
    }

    @Test
    fun restoreDisablesDuplicateRequestsAndDismissedErrorIsConsumedBeforeRetry() {
        val flow = MutableStateFlow(SingboxSettingsUiState())
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        every { model.state } returns flow
        every { model.onRestoreDefaults() } answers {
            flow.value = flow.value.copy(isRestoringDefaults = true)
        }
        every { model.consumeRestoreError() } answers {
            flow.value = flow.value.copy(restoreError = null)
        }
        rule.setContent { OzeroTheme { SingboxAdvancedSettingsScreen(onBack = {}, viewModel = model) } }
        val restore = rule.onNodeWithTag("singbox_restore_defaults_button")
        val confirm = hasText(rule.activity.getString(R.string.singbox_restore_defaults_button)) and
            hasAnyAncestor(isDialog())
        restore.performScrollTo().performClick()
        rule.onNode(confirm).performClick()
        restore.assertIsNotEnabled()
        verify(exactly = 1) { model.onRestoreDefaults() }
        rule.runOnIdle { flow.value = flow.value.copy(isRestoringDefaults = false, restoreError = "storage busy") }
        val notice = rule.onNodeWithText("storage busy")
        notice.assertExists()
        verify(exactly = 0) { model.consumeRestoreError() }
        rule.mainClock.advanceTimeBy(6_000)
        notice.assertDoesNotExist()
        verify(exactly = 1) { model.consumeRestoreError() }
        restore.assertIsEnabled().performScrollTo().performClick()
        rule.onNode(confirm).performClick()
        restore.assertIsNotEnabled()
        rule.runOnIdle { flow.value = flow.value.copy(isRestoringDefaults = false) }
        restore.assertIsEnabled()
        notice.assertDoesNotExist()
        verify(exactly = 2) { model.onRestoreDefaults() }
    }

    @Test
    fun telegramDirectPortReplacementClearsLaunchFailureAndChangingTrafficModeHidesTheAddress() {
        val state = mutableStateOf<TunnelState>(TunnelState.Connected(EngineId.TGWSS, 1080))
        val mode = mutableStateOf(TrafficMode.PROXY)
        val context = object : ContextWrapper(rule.activity) {
            override fun startActivity(intent: Intent) {
                throw ActivityNotFoundException()
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                OzeroTheme { TelegramWssSettingsScreen(state.value, mode.value, {}, {}, {}) }
            }
        }
        text(R.string.tgwss_open).performClick()
        text(R.string.tgwss_open_failed).assertExists()
        rule.runOnIdle { state.value = TunnelState.Connected(EngineId.TGWSS, 2080) }
        text(R.string.tgwss_open_failed).assertDoesNotExist()
        val old = rule.onNodeWithText(rule.activity.getString(R.string.tgwss_address, 1080))
        val current = rule.onNodeWithText(rule.activity.getString(R.string.tgwss_address, 2080))
        old.assertDoesNotExist()
        current.assertExists()
        rule.runOnIdle { mode.value = TrafficMode.TUN }
        current.assertDoesNotExist()
        text(R.string.tgwss_open).assertDoesNotExist()
        text(R.string.main_status_connected).assertExists()
        rule.runOnIdle { mode.value = TrafficMode.PROXY }
        text(R.string.main_status_connected).assertDoesNotExist()
        current.assertExists()
        text(R.string.tgwss_open).assertIsEnabled()
    }
}
