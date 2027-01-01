package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StrategyLiveFailureReceiptComposeTest : StrategyScreenFixture() {
    @Test
    fun openErrorDialogDismissesTheMostRecentDomainFailure() {
        bindModel()
        val failure = MutableStateFlow<DomainListFailureReceipt?>(DomainListFailureReceipt(1, DomainListFailure.Read))
        every { model.domainListFailure } returns failure
        every { model.onDomainListErrorDismiss(any()) } answers { failure.value = null }
        compose.setContent { OzeroTheme { StrategyTestScreen(onBack = {}, viewModel = model) } }

        text(R.string.domain_list_read_failed).assertIsDisplayed()
        update { failure.value = DomainListFailureReceipt(2, DomainListFailure.Write) }
        text(R.string.domain_list_read_failed).assertDoesNotExist()
        text(R.string.domain_list_write_failed).assertIsDisplayed()
        text(R.string.strategy_test_error_close).performClick()

        verify(exactly = 1) { model.onDomainListErrorDismiss(2) }
        verify(exactly = 0) { model.onDomainListErrorDismiss(1) }
        tag("strategy_test_error_dialog").assertDoesNotExist()
    }
}
