package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.RoutingRulePreviewLabels
import ru.ozero.shared.routingui.RoutingConfig

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingPreviewLocaleComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun changingLanguageClearsPreviewErrorAndRetryUsesRetainedDomain() {
        val language = mutableStateOf("en")
        val attempts = AtomicInteger()
        val query = AtomicReference<String>()
        compose.setContent {
            OzeroTheme {
                RoutingRulePreviewCard(
                    config = RoutingConfig(),
                    labels = RoutingRulePreviewLabels(languageTag = language.value),
                    preview = { _, input ->
                        query.set(input)
                        attempts.incrementAndGet()
                        error("unavailable")
                    },
                )
            }
        }
        compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("example.org")
        compose.onNodeWithText("Check").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Could not check the rule. Try again.").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Check").assertIsEnabled()
        compose.runOnIdle { language.value = "ru" }
        compose.onNodeWithTag("routing_rule_preview_result").assertDoesNotExist()
        compose.onNodeWithText("Проверить").assertIsEnabled().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Не удалось проверить правило. Повторите попытку.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Проверить").assertIsEnabled()
        assertEquals(2, attempts.get())
        assertEquals("example.org", query.get())
    }

    @Test
    fun retryHidesOldFailureUntilTheNewResultIsReady() {
        val calls = AtomicInteger()
        val releaseRetry = CountDownLatch(1)
        compose.setContent {
            OzeroTheme {
                RoutingRulePreviewCard(
                    config = RoutingConfig(),
                    labels = RoutingRulePreviewLabels(languageTag = "en"),
                    preview = { _, _ ->
                        if (calls.incrementAndGet() == 1) error("unavailable")
                        check(releaseRetry.await(10, TimeUnit.SECONDS))
                        "new result"
                    },
                )
            }
        }
        val check = compose.onNodeWithText("Check")
        compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("example.org")
        check.performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Could not check the rule. Try again.").fetchSemanticsNodes().isNotEmpty()
        }
        check.assertIsEnabled().performClick()
        try {
            compose.waitUntil(5_000) { calls.get() == 2 }
            check.assertIsNotEnabled()
            compose.onNodeWithTag("routing_rule_preview_result").assertDoesNotExist()
        } finally {
            releaseRetry.countDown()
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("new result").fetchSemanticsNodes().isNotEmpty() }
        check.assertIsEnabled()
    }
}
