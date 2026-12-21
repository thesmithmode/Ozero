package ru.ozero.app.ui

import android.app.Application
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.core.view.descendants
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertFalse
import org.robolectric.shadows.ShadowDialog
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginegfvpn.GfVpnCaptchaState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w420dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GfVpnCaptchaDialogComposeMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `pending null keeps real captcha dialog absent`() {
        val owner = Any()
        try {
            assertNull(GfVpnCaptchaState.challenge.value)
            composeRule.setContent { OzeroTheme { GfVpnCaptchaDialog() } }
            val app = ApplicationProvider.getApplicationContext<Application>()
            composeRule.onAllNodesWithText(app.getString(R.string.gfvpn_captcha_title)).assertCountEquals(0)
            composeRule.onAllNodesWithText(app.getString(R.string.gfvpn_captcha_summary)).assertCountEquals(0)
            composeRule.onAllNodesWithText(app.getString(R.string.gfvpn_captcha_cancel)).assertCountEquals(0)
        } finally {
            GfVpnCaptchaState.clear(owner)
        }
    }

    @Test
    fun `valid challenge shows localized dialog details and cancel dismisses once`() {
        val owner = Any()
        val dismissCalls = AtomicInteger()
        val app = ApplicationProvider.getApplicationContext<Application>()
        try {
            assertTrue(
                GfVpnCaptchaState.publish(
                    owner,
                    "http://127.0.0.1:43125/captcha?token=test",
                    Runnable { dismissCalls.incrementAndGet() },
                ),
            )
            composeRule.setContent { OzeroTheme { GfVpnCaptchaDialog() } }

            composeRule.onNodeWithText(app.getString(R.string.gfvpn_captcha_title)).assertIsDisplayed()
            composeRule.onNodeWithText(app.getString(R.string.gfvpn_captcha_summary)).assertIsDisplayed()
            composeRule.runOnIdle {
                val root = ShadowDialog.getLatestDialog().window!!.decorView
                val web = (root as android.view.ViewGroup).descendants.filterIsInstance<WebView>().single()
                val client = web.webViewClient
                fun request(port: Int) = mockk<WebResourceRequest> {
                    every { url } returns Uri.parse("http://127.0.0.1:$port/image")
                }
                val local = request(43125)
                val otherPort = request(43126)
                assertFalse(client.shouldOverrideUrlLoading(web, local))
                assertNull(client.shouldInterceptRequest(web, local))
                assertTrue(client.shouldOverrideUrlLoading(web, otherPort))
                assertEquals(403, client.shouldInterceptRequest(web, otherPort)?.statusCode)
            }
            composeRule.onNodeWithText(app.getString(R.string.gfvpn_captcha_cancel))
                .assertIsDisplayed()
                .performClick()

            composeRule.onAllNodesWithText(app.getString(R.string.gfvpn_captcha_title)).assertCountEquals(0)
            assertNull(GfVpnCaptchaState.challenge.value)
            assertEquals(1, dismissCalls.get())
        } finally {
            GfVpnCaptchaState.clear(owner)
        }
    }

    @Test
    fun `back dismissal only cancels current replacement challenge and invokes it once`() {
        val oldOwner = Any()
        val currentOwner = Any()
        val oldDismissCalls = AtomicInteger()
        val currentDismissCalls = AtomicInteger()
        val app = ApplicationProvider.getApplicationContext<Application>()
        try {
            assertTrue(
                GfVpnCaptchaState.publish(
                    oldOwner,
                    "http://localhost:43126/old",
                    Runnable { oldDismissCalls.incrementAndGet() },
                ),
            )
            val staleChallenge = requireNotNull(GfVpnCaptchaState.challenge.value)
            composeRule.setContent { OzeroTheme { GfVpnCaptchaDialog() } }
            composeRule.onNodeWithText(app.getString(R.string.gfvpn_captcha_title)).assertIsDisplayed()

            assertTrue(
                GfVpnCaptchaState.publish(
                    currentOwner,
                    "http://localhost:43127/current",
                    Runnable { currentDismissCalls.incrementAndGet() },
                ),
            )
            composeRule.waitForIdle()
            GfVpnCaptchaState.cancel(staleChallenge)
            composeRule.onNodeWithText(app.getString(R.string.gfvpn_captcha_title)).assertIsDisplayed()
            assertEquals(0, oldDismissCalls.get())
            assertEquals(0, currentDismissCalls.get())

            pressBack()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText(app.getString(R.string.gfvpn_captcha_title)).assertCountEquals(0)
            assertNull(GfVpnCaptchaState.challenge.value)
            assertEquals(0, oldDismissCalls.get())
            assertEquals(1, currentDismissCalls.get())
            GfVpnCaptchaState.cancel(staleChallenge)
            assertEquals(1, currentDismissCalls.get())
        } finally {
            GfVpnCaptchaState.clear(oldOwner)
            GfVpnCaptchaState.clear(currentOwner)
        }
    }
}
