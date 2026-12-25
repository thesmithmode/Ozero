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
class StrategyDomainFailureComposeTest : StrategyScreenFixture() {
    @Test
    fun domainFailuresShowTheirOwnMessageAndDismissTheCorrectReceipt() {
        bindModel()
        val failure = MutableStateFlow<DomainListFailureReceipt?>(null)
        every { model.domainListFailure } returns failure
        every { model.onDomainListErrorDismiss(any()) } answers { failure.value = null }
        compose.setContent { OzeroTheme { StrategyTestScreen(onBack = {}, viewModel = model) } }
        val cases = listOf(
            DomainListFailure.Read to R.string.domain_list_read_failed,
            DomainListFailure.Write to R.string.domain_list_write_failed,
            DomainListFailure.InvalidDomain to R.string.domain_list_invalid_domain,
        )
        cases.forEachIndexed { index, (kind, message) ->
            val id = index.toLong() + 1
            update { failure.value = DomainListFailureReceipt(id, kind) }
            text(message).assertIsDisplayed()
            text(R.string.strategy_test_error_close).performClick()
            verify(exactly = 1) { model.onDomainListErrorDismiss(id) }
            tag("strategy_test_error_dialog").assertDoesNotExist()
        }
    }

    @Test
    fun scanErrorTakesPrecedenceAndDismissalLeavesDomainReceiptVisible() {
        bindModel()
        val failure = MutableStateFlow<DomainListFailureReceipt?>(DomainListFailureReceipt(42, DomainListFailure.Write))
        every { model.domainListFailure } returns failure
        every { model.onDomainListErrorDismiss(any()) } answers { failure.value = null }
        error.value = StrategyTestError.NoSites
        compose.setContent { OzeroTheme { StrategyTestScreen(onBack = {}, viewModel = model) } }
        text(R.string.strategy_test_no_sites).assertIsDisplayed()
        text(R.string.strategy_test_error_close).performClick()
        verify(exactly = 1) { model.onErrorDismiss() }
        text(R.string.domain_list_write_failed).assertIsDisplayed()
        text(R.string.strategy_test_error_close).performClick()
        verify(exactly = 1) { model.onDomainListErrorDismiss(42) }
        tag("strategy_test_error_dialog").assertDoesNotExist()
    }
}
