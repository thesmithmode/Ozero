package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import io.mockk.every
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxInsecureBackDismissComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun backRejectsInsecureRetryAndLaterConfirmationRequiresANewPrompt() {
        every { model.onConfirmInsecureRefresh(any()) } answers {
            state.value = state.value.copy(pendingInsecureRefreshGroupId = null)
        }
        render(state.value.copy(pendingInsecureRefreshGroupId = group.id))
        text(R.string.singbox_insecure_retry_message).assertExists()

        pressBack()
        text(R.string.singbox_insecure_retry_message).assertDoesNotExist()
        verify(exactly = 1) { model.onConfirmInsecureRefresh(false) }
        verify(exactly = 0) { model.onConfirmInsecureRefresh(true) }

        update { copy(pendingInsecureRefreshGroupId = group.id) }
        text(R.string.singbox_insecure_retry_confirm).performClick()
        text(R.string.singbox_insecure_retry_message).assertDoesNotExist()
        verify(exactly = 1) { model.onConfirmInsecureRefresh(true) }
    }
}
