package ru.ozero.app.ui.settings.engines.singbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxRegularGroupSaveTest {
    @Test
    fun unexpectedFailureIsPropagatedAndNotMaskedAsStorage() = verifyFailure(IllegalStateException("fixture"))

    @Test
    fun cancellationIsNotReportedAsStorage() = verifyFailure(CancellationException("fixture"))

    private fun verifyFailure(failure: Exception) = runTest {
        var uncaught: Throwable? = null
        val scope = CoroutineScope(
            coroutineContext + SupervisorJob() + CoroutineExceptionHandler { _, error -> uncaught = error }
        )
        val state = MutableStateFlow(SingboxSettingsUiState(showAddGroupDialog = true, addGroupName = "Draft"))
        try {
            SingboxRegularGroupSave(scope, state) { _, _ -> throw failure }.start("Draft", "https://example.test")
            advanceUntilIdle()
            assertSame(if (failure is CancellationException) null else failure, uncaught)
            assertNull(state.value.addGroupError)
            assertTrue(state.value.showAddGroupDialog)
            assertEquals("Draft", state.value.addGroupName)
            assertFalse(state.value.savingAddGroup)
        } finally {
            scope.cancel()
        }
    }
}
