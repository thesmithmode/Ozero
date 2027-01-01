package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FptnTokenCardStateComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun maskedDraftRequiresTextAndSavingLocksEditing() {
        val draft = mutableStateOf("")
        val saving = mutableStateOf(false)
        var saves = 0
        compose.setContent {
            OzeroTheme {
                FptnTokenCard(
                    tokenDraft = draft.value,
                    error = null,
                    labels = FptnTokenLabels("Token", "Description", "Token value", "Save", "Edit", "Bot"),
                    tokenEditing = true,
                    tokenSaving = saving.value,
                    onDraftChange = { draft.value = it },
                    onEdit = {},
                    onSave = { saves++ },
                    maskDraft = true,
                )
            }
        }
        compose.onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        compose.onNodeWithTag("fptn_token_field").performTextReplacement("  ")
        compose.onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        compose.onNodeWithTag("fptn_token_field").performTextReplacement("token")
        compose.onNodeWithTag("fptn_token_save").assertIsEnabled().performClick()
        compose.runOnIdle { saving.value = true }
        compose.onNodeWithTag("fptn_token_field").assertIsNotEnabled()
        compose.onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        assertEquals(1, saves)
    }
}
