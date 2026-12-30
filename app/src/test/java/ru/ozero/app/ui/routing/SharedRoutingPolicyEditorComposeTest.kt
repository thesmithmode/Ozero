package ru.ozero.app.ui.routing

import android.app.Application
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.shared.routingui.RoutingPolicyEditorBranchMatrixTest
import ru.ozero.shared.routingui.RoutingPolicyEditorContentTest
import ru.ozero.shared.routingui.RoutingPolicyEditorSelectorDraftBoundaryMatrixTest
import ru.ozero.shared.routingui.RoutingPolicyEditorTransitionTest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1280dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingPolicyEditorComposeTest {
    private val editor = object : RoutingPolicyEditorContentTest() {}
    private val editorBranches = object : RoutingPolicyEditorBranchMatrixTest() {}
    private val editorTransitions = object : RoutingPolicyEditorTransitionTest() {}
    private val editorBoundary = object : RoutingPolicyEditorSelectorDraftBoundaryMatrixTest() {}

    @Test
    fun editorAddExport() = editor.addingRuleAndExportingReportTheCurrentPolicy()

    @Test
    fun editorDefaults() = editor.defaultActionAndSelectorEditsUpdateThePolicyModel()

    @Test
    fun editorReadOnly() = editor.readOnlyEditorDisablesImportAndRuleCreationButAllowsExport()

    @Test
    fun editorImport() = editorBranches.importPanelRequiresNonblankJsonAndReportsAppliedPayload()

    @Test
    fun editorActions() = editorBranches.editorActionMatrixSelectsEngineAndClearsEngineForDirectOrBlock()

    @Test
    fun editorStaleEngine() = editorBranches.staleEngineSelectionFallsBackToActiveEngineAndCanSelectAvailableEngine()

    @Test
    fun editorSelectors() = editorBranches.selectorMatrixNormalizesDomainsDeduplicatesAndKeepsRuleApplicableOnClear()

    @Test
    fun editorPriority() = editorBranches.priorityInputUpdatesOnlyForValidBoundsAndReadOnlyFieldsStayDisabled()

    @Test
    fun editorLockedFields() = editorBranches.readOnlyRuleFieldsDisableImportAndAddition()

    @Test
    fun editorRuleLimit() = editorBranches.ruleLimitDisablesAdditionAndExportStillSeesCurrentSnapshot()

    @Test
    fun editorTargetTransitions() =
        editorTransitions.ruleTargetChangesLeaveTheDefaultUntouchedAndDeduplicateEngineChoices()

    @Test
    fun editorSelectorRemoval() =
        editorTransitions.eachSelectorRejectsRemovingItsLastValueButAcceptsRemovalAfterAddingAnotherKind()

    @Test
    fun editorLockedTransition() =
        editorTransitions.disablingEditingLocksOpenImportAndRuleControlsWhileExportRemainsCurrent()

    @Test
    fun editorSelectorLimit() =
        editorBoundary.overLimitDraftIsNotAppliedAndCanRecoverWhenReducedToTheLimit()
}
