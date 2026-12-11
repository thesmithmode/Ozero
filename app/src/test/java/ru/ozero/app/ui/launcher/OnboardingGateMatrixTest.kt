package ru.ozero.app.ui.launcher

import android.app.Application
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.settings.UserFlags
import ru.ozero.app.settings.UserFlagsRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnboardingGateMatrixTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun `loading gate blocks both destinations then shows onboarding and returns to main on completion`() {
        val result = CompletableDeferred<Boolean>()
        val flags = FakeUserFlagsRepository { result.await() }
        composeRule.setContent {
            OnboardingGate(
                userFlags = flags,
                main = { Text("main destination") },
                onboardingContent = { onCompleted ->
                    Text("onboarding destination")
                    Button(onClick = onCompleted) { Text("finish fake onboarding") }
                },
            )
        }

        composeRule.onAllNodesWithText("main destination").assertCountEquals(0)
        composeRule.onAllNodesWithText("onboarding destination").assertCountEquals(0)
        result.complete(false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("onboarding destination").assertIsDisplayed()
        composeRule.onAllNodesWithText("main destination").assertCountEquals(0)

        composeRule.onNodeWithText("finish fake onboarding").performClick()
        composeRule.onNodeWithText("main destination").assertIsDisplayed()
        composeRule.onAllNodesWithText("onboarding destination").assertCountEquals(0)
    }

    @Test
    fun `completed onboarding routes directly to main`() {
        val flags = FakeUserFlagsRepository { true }
        composeRule.setContent {
            OnboardingGate(
                userFlags = flags,
                main = { Text("main destination") },
                onboardingContent = { Text("onboarding destination") },
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("main destination").assertIsDisplayed()
        composeRule.onAllNodesWithText("onboarding destination").assertCountEquals(0)
    }

    @Test
    fun `repository error defaults to main`() {
        val flags = FakeUserFlagsRepository { error("fixture flags read failure") }
        composeRule.setContent {
            OnboardingGate(
                userFlags = flags,
                main = { Text("main destination") },
                onboardingContent = { Text("onboarding destination") },
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("main destination").assertIsDisplayed()
        composeRule.onAllNodesWithText("onboarding destination").assertCountEquals(0)
    }

    private class FakeUserFlagsRepository(
        private val onboardingResult: suspend () -> Boolean,
    ) : UserFlagsRepository {
        override val flags: Flow<UserFlags> = emptyFlow()
        override suspend fun isBatteryPromptShown(): Boolean = false
        override suspend fun markBatteryPromptShown() = Unit
        override suspend fun isOnboardingCompleted(): Boolean = onboardingResult()
        override suspend fun markOnboardingCompleted() = Unit
    }
}
