package ru.ozero.app.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.SettingsScreenContent
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.app.ui.settings.SettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h850dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExternalScreenActionsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private class Host(base: Context, val available: Boolean) : ContextWrapper(base) {
        val requests = mutableListOf<Intent>()

        override fun startActivity(intent: Intent) {
            requests.add(intent)
            if (!available) throw ActivityNotFoundException()
        }
    }

    @Test
    fun aboutIconAndTextUseTheCurrentHostEvenAfterMissingBrowser() {
        val unavailable = Host(rule.activity, false)
        val available = Host(rule.activity, true)
        val host = mutableStateOf(unavailable)
        val dark = mutableStateOf(true)
        var backs = 0
        val main = mockk<MainViewModel>()
        val destination = RootNavigationDestination(
            screen = TopScreen.About,
            onBack = { backs++ },
            onConnectClick = { error("Unexpected connect") },
            onOpenEngineParams = { error("Unexpected engine") },
            destinations = emptyMap(),
        )
        rule.setContent {
            CompositionLocalProvider(LocalContext provides host.value) {
                OzeroTheme(darkTheme = dark.value) { RootNavigationScreens(destination, main) }
            }
        }
        val links = rule.onAllNodes(hasAnyAncestor(hasTestTag("about_telegram")) and hasClickAction())
        links[0].performClick()
        links[1].performClick()
        rule.runOnIdle { host.value = available }
        links[1].performClick()
        rule.runOnIdle { dark.value = false }
        links[0].performClick()
        rule.runOnIdle {
            for (context in listOf(unavailable, available)) {
                assertEquals(2, context.requests.size)
                context.requests.forEach {
                    assertEquals(Intent.ACTION_VIEW, it.action)
                    assertEquals("https://t.me/vpn_ozero", it.dataString)
                    assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, it.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            rule.activity.onBackPressedDispatcher.onBackPressed()
            assertEquals(1, backs)
        }
    }

    @Test
    fun alwaysOnBannerCanRetryOnNewHostAfterSettingsActivityWasUnavailable() {
        val unavailable = Host(rule.activity, false)
        val available = Host(rule.activity, true)
        val host = mutableStateOf(unavailable)
        val dark = mutableStateOf(true)
        val model = SettingsModel.DEFAULT.copy(killswitchEnabled = true, alwaysOnBannerDismissed = false)
        var backs = 0
        rule.setContent {
            CompositionLocalProvider(LocalContext provides host.value) {
                OzeroTheme(darkTheme = dark.value) {
                    SettingsScreenContent(
                        state = SettingsUiState.Content(model),
                        onBack = { backs++ },
                        onIpv6Toggle = {},
                        onAutoStartToggle = {},
                        onManualEngineSelect = {},
                    )
                }
            }
        }
        val configure = hasText(rule.activity.getString(R.string.settings_always_on_banner_configure))
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(configure)
        rule.onNode(configure).performClick()
        rule.runOnIdle { host.value = available }
        rule.onNode(configure).performClick()
        rule.runOnIdle { dark.value = false }
        rule.onNode(configure).performClick()
        rule.onNodeWithTag(SettingsTestTags.BACK).performClick()
        rule.runOnIdle {
            assertEquals(1, backs)
            assertEquals(1, unavailable.requests.size)
            assertEquals(2, available.requests.size)
            for (intent in unavailable.requests + available.requests) {
                assertEquals("android.net.vpn.SETTINGS", intent.action)
                assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
