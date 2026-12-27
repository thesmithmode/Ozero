package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.SharedHomeControlsChecks
import ru.ozero.app.ui.SharedSettingsChoicesChecks
import ru.ozero.app.ui.SharedUiChecks

@OptIn(ExperimentalTestApi::class)
class SharedUiContractTest {
    private fun verify(check: SharedUiChecks.() -> Unit) = runComposeUiTest {
        SharedUiChecks(this) { setContent(it) }.check()
    }

    @Test
    fun homeControlsAtPhoneWidth() = runComposeUiTest {
        SharedHomeControlsChecks(this) { setContent(it) }.controlsAtPhoneWidth()
    }

    @Test
    fun compactHomeStatusChanges() = runComposeUiTest {
        SharedHomeControlsChecks(this) { setContent(it) }
            .homeStatusChanges(true) { action -> runOnIdle { action() } }
    }

    @Test
    fun regularHomeStatusChanges() = runComposeUiTest {
        SharedHomeControlsChecks(this) { setContent(it) }
            .homeStatusChanges(false) { action -> runOnIdle { action() } }
    }

    @Test
    fun settingsChoices() = runComposeUiTest {
        SharedSettingsChoicesChecks(this) { setContent(it) }
            .choices { action -> runOnIdle { action() } }
    }

    @Test
    fun neutralAndDisabledDisc() = runComposeUiTest {
        SharedHomeControlsChecks(this) { setContent(it) }
            .neutralAndDisabledDisc { action -> runOnIdle { action() } }
    }

    @Test
    fun regularHomeSpacingWithoutGapContent() = runComposeUiTest {
        SharedHomeControlsChecks(this) { setContent(it) }.regularHomeSpacing(false)
    }

    @Test
    fun regularHomeSpacingWithGapContent() = runComposeUiTest {
        SharedHomeControlsChecks(this) { setContent(it) }.regularHomeSpacing(true)
    }

    @Test
    fun settingsRows() = verify { settingsRows() }

    @Test
    fun trafficPeriods() = verify { trafficPeriods() }

    @Test
    fun exitNode() = verify { exitNode() }

    @Test
    fun aboutChannel() = verify { aboutChannel() }

    @Test
    fun operaSelection() = verify { operaSelection() }

    @Test
    fun tokenDraft() = verify { tokenDraft() }

    @Test
    fun warpMasqueSelectionAndEmptyActions() = verify { warpMasqueSelectionAndEmptyActions() }

    @Test
    fun masqueConsent() = verify { masqueConsent() }

    @Test
    fun lockedSettings() = verify { lockedSettings() }

    @Test
    fun fixedPeriods() = verify { fixedPeriods() }

    @Test
    fun masqueCancel() = verify { masqueCancel() }

    @Test
    fun operaSaveError() = verify { operaSaveError() }

    @Test
    fun priorityMoves() = verify { priorityMoves() }

    @Test
    fun trafficResize() = verify { trafficResize {} }
}
