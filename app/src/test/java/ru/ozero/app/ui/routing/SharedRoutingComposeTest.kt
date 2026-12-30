package ru.ozero.app.ui.routing

import android.app.Application
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.shared.routingui.SplitTunnelContentBranchMatrixTest
import ru.ozero.shared.routingui.SplitTunnelContentControlEdgeMatrixTest
import ru.ozero.shared.routingui.SplitTunnelContentSelectionMatrixTest
import ru.ozero.shared.routingui.SplitTunnelContentTest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1280dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingComposeTest {
    private val split = object : SplitTunnelContentTest() {}
    private val splitBranches = object : SplitTunnelContentBranchMatrixTest() {}
    private val splitControls = object : SplitTunnelContentControlEdgeMatrixTest() {}
    private val splitSelection = object : SplitTunnelContentSelectionMatrixTest() {}

    @Test
    fun splitLoading() = split.loadingStateShowsOnlyTheProgressIndicator()

    @Test
    fun splitEditing() = split.editableSegmentedModeFiltersAndSelectsApplications()

    @Test
    fun splitReadOnly() = split.readOnlyCardModeDisablesEditingAndShowsUnavailableFields()

    @Test
    fun splitMissingMode() = split.missingModeUsesEmptyDescriptionAndDoesNotShowApplicationControls()

    @Test
    fun splitProvidedIcon() = split.preloadedAppIconIsReusedWithoutCallingIconLoader()

    @Test
    fun splitDefaultDescription() = split.selectedModeDescriptionUsesModeDefaultWhenNoOverrideIsProvided()

    @Test
    fun splitEmptyAndRows() = splitBranches.applicationModeShowsEmptyStateOrRowsAndNormalizesModeMatching()

    @Test
    fun splitSearch() = splitBranches.selectedApplicationModeRendersRowsAndCustomSearchCallback()

    @Test
    fun splitUnknownMode() = splitBranches.unknownModeShowsOptionalDescriptionAndPlatformFieldGating()

    @Test
    fun splitCards() = splitBranches.modeCardsExposeAvailabilityAndOnlyEnabledEditableOptionsRespond()

    @Test
    fun splitReadOnlySelection() = splitBranches.readOnlyApplicationModeAndClearAllRespectSelectionCount()

    @Test
    fun splitClearVisibility() = splitBranches.clearAllIsHiddenWhenSelectionIsEmptyAndDescriptionCanBeSuppressed()

    @Test
    fun splitSegments() = splitControls.segmentedControlsExposeSelectedDisabledAndChangeCallbacks()

    @Test
    fun splitPlatformFields() = splitControls.platformFieldsAllowInputOnlyWhenBothGatesAreOpen()

    @Test
    fun splitLoadedIcon() = splitControls.appIconLoaderCanPopulateAVisibleNonSystemRow()

    @Test
    fun splitClearAll() = splitSelection.clearAllTruthTableCombinesVisibilitySelectionAndEditability()

    @Test
    fun splitToggleDirections() = splitSelection.applicationSelectionCallbackReportsBothDirectionsAcrossIconSources()

    @Test
    fun splitReload() = splitSelection.selectionSurvivesFilteringAndReadOnlyReloadAcrossModePresentations()
}
