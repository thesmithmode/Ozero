package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginefptn.FptnToken
import java.io.IOException
import java.util.Base64
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1300dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FptnEditRecoveryActionsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun token(name: String): String {
        val json =
            """{"username":"fixture","password":"test","servers":[""" +
                """{"name":"$name","host":"node.example","port":443}]}"""
        return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray())
    }

    private fun tokenState(token: String) = FptnSettingsUiState(
        savedToken = token,
        tokenData = requireNotNull(FptnToken.parse(token)),
    )

    private fun click(tag: String) = rule.onNodeWithTag(tag).performScrollTo().performClick()
    private fun edit(value: String) =
        rule.onNodeWithTag("fptn_token_field").performScrollTo().performTextReplacement(value)

    @Test
    fun queuedSaveActionsShareOneWrite() {
        val original = token("Original")
        val replacement = token("Replacement")
        val release = CompletableDeferred<Unit>()
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        every { model.uiState } returns MutableStateFlow(tokenState(original))
        coEvery { model.onTokenSave(replacement) } coAnswers { release.await() }
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        click("fptn_token_edit")
        edit(replacement)
        val action = rule.onNodeWithTag("fptn_token_save").performScrollTo()
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action
        try {
            rule.runOnIdle {
                // Two queued accessibility actions may arrive before the button recomposes as disabled.
                assertTrue(requireNotNull(action).invoke())
                action.invoke()
            }
            rule.waitForIdle()
            coVerify(exactly = 1) { model.onTokenSave(replacement) }
        } finally {
            rule.runOnIdle { release.complete(Unit) }
        }
        rule.onNodeWithTag("fptn_token_edit").assertExists()
        coVerify(exactly = 1) { model.onTokenSave(replacement) }
    }

    @Test
    fun failedEditCanBeCorrectedAndSaved() {
        val original = token("Original")
        val failed = token("Failed")
        val corrected = token("Corrected")
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        every { model.uiState } returns MutableStateFlow(tokenState(original))
        coEvery { model.onTokenSave(failed) } throws IOException("write failed")
        coEvery { model.onTokenSave(corrected) } returns Unit
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        click("fptn_token_edit")
        edit(failed)
        click("fptn_token_save")
        rule.onNodeWithText(rule.activity.getString(R.string.fptn_token_save_error)).assertExists()
        rule.mainClock.advanceTimeBy(6000)
        rule.onNodeWithTag("fptn_token_field").assertTextContains(failed)
        edit(corrected)
        click("fptn_token_save")
        rule.onNodeWithTag("fptn_token_edit").assertExists()
        coVerify(exactly = 1) { model.onTokenSave(failed) }
        coVerify(exactly = 1) { model.onTokenSave(corrected) }
    }

    @Test
    fun unrelatedSavedSettingsChangePreservesTokenDraft() {
        val saved = token("Original")
        val state = MutableStateFlow(tokenState(saved))
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        every { model.uiState } returns state
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        click("fptn_token_edit")
        edit("unfinished draft")
        rule.runOnIdle { state.value = state.value.copy(reconnectOnIpChange = true) }
        rule.onNodeWithTag("fptn_token_field").assertTextContains("unfinished draft")
        rule.onNodeWithTag("fptn_token_save").assertIsEnabled()
        coVerify(exactly = 0) { model.onTokenSave(any()) }
    }

    @Test
    fun savedTokenInvalidationAndReplacementResetEditor() {
        val saved = token("Original")
        val replacement = token("Replacement")
        val state = MutableStateFlow(tokenState(saved))
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        every { model.uiState } returns state
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        click("fptn_token_edit")
        edit("unfinished draft")
        rule.runOnIdle { state.value = FptnSettingsUiState(savedToken = "invalid", tokenInvalid = true) }
        rule.onNodeWithTag("fptn_token_field").assertTextContains("invalid")
        rule.onNodeWithText(rule.activity.getString(R.string.fptn_token_invalid)).assertExists()
        rule.runOnIdle { state.value = tokenState(replacement) }
        rule.onNodeWithTag("fptn_token_edit").assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.fptn_token_invalid)).assertDoesNotExist()
        click("fptn_token_edit")
        rule.onNodeWithTag("fptn_token_field").assertTextContains(replacement)
        coVerify(exactly = 0) { model.onTokenSave(any()) }
    }
}
