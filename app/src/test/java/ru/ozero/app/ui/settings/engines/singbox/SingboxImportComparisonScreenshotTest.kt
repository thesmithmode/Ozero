package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.view.drawToBitmap
import androidx.test.espresso.AppNotIdleException
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxImportComparisonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    fun idleDiagnosticReportsComposeRootFlags() {
        compose.setContent { view = LocalView.current }
        compose.runOnIdle {
            val root = view as ViewRootForTest
            assertEquals(
                " pendingMeasureOrLayout=${root.hasPendingMeasureOrLayout}" +
                    " lifecycleResumed=${root.isLifecycleInResumedState}",
                composeRootFlags(view),
            )
            assertNull(composeRootFlags(compose.activity.window.decorView))
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun emptyScreenAndImportDialogs() {
        val state = MutableStateFlow(SingboxSettingsUiState(isAutoSelectMode = true))
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val chain = mockk<ByeDpiChainViewModel>(relaxed = true)
        every { model.state } returns state
        every { chain.state } returns MutableStateFlow(ByeDpiChainState(available = true, idle = true))
        every { model.onShowAddMenu(any()) } answers { state.value = state.value.copy(showAddMenu = firstArg()) }
        every { model.onAddGroupDialog(any()) } answers {
            state.value = state.value.copy(showAddGroupDialog = firstArg())
        }
        every { model.onAddGroupFieldChanged(name = any()) } answers {
            state.value = state.value.copy(addGroupName = firstArg())
        }
        every { model.onAddGroupFieldChanged(url = any()) } answers {
            state.value = state.value.copy(addGroupUrl = secondArg())
        }
        every { model.onShowAddManualLinksDialog(any()) } answers {
            state.value = state.value.copy(showAddMenu = false, showAddManualLinksDialog = firstArg())
        }
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 720.dp).testTag("singbox_import_screen")) {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chain)
                }
            }
        }
        val viewport = compose.onNodeWithTag("singbox_import_screen").assertIsDisplayed()
        compose.onNodeWithTag("singbox_auto_mode_item").assertDoesNotExist()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-empty-360.png") }
        compose.onNodeWithTag("singbox_add_button").performClick()
        compose.onNodeWithText("Import from file").assertIsDisplayed()
        saveSingboxStateScreenshot(compose, compose.onNode(isPopup()), "import-menu")
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Add subscription").performClick()
        compose.mainClock.advanceTimeBy(300)
        finishDialogLayout("Subscription")
        try {
            compose.onNodeWithText("New subscription").assertIsDisplayed()
        } catch (failure: AppNotIdleException) {
            addIdleDiagnostic(failure, state.value)
            throw failure
        }
        compose.onNodeWithTag("singbox_add_group_confirm").assertIsEnabled()
        saveSingboxStateScreenshot(compose, compose.onNode(isDialog()), "subscription-empty-dialog")
        compose.onNodeWithTag("singbox_add_group_name").performTextInput("Fixture")
        compose.mainClock.advanceTimeByFrame()
        finishDialogLayout("Subscription name")
        compose.onNodeWithTag("singbox_add_group_url").performTextInput("https://example.org/sub")
        compose.mainClock.advanceTimeByFrame()
        finishDialogLayout("Subscription URL")
        compose.onNodeWithTag("singbox_add_group_name")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("Fixture")))
        compose.onNodeWithTag("singbox_add_group_url")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.EditableText,
                    AnnotatedString("https://example.org/sub"),
                ),
            )
        saveSingboxStateScreenshot(compose, compose.onNode(isDialog()), "subscription-dialog")
        compose.onNodeWithText("Cancel").performClick()
        compose.mainClock.advanceTimeBy(300)
        verify(exactly = 1) { model.onAddGroupDialog(false) }
        compose.onNodeWithTag("singbox_add_button").performClick()
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithText("Add links manually").performClick()
        compose.mainClock.advanceTimeBy(300)
        finishDialogLayout("Manual links")
        compose.onNodeWithText("Add links manually").assertIsDisplayed()
        saveSingboxStateScreenshot(compose, compose.onNode(isDialog()), "manual-links-dialog")
        compose.onNodeWithText("Cancel").performClick()
        verify(exactly = 1) { model.onShowAddManualLinksDialog(false) }
    }

    @Test
    fun failedSubscriptionAt360Dp() {
        val group = SubscriptionGroup(
            id = 8, name = "Fixture subscription", subscriptionUrl = "https://example.org/sub",
            lastRefreshErrorCode = "network",
        )
        val state = MutableStateFlow(
            SingboxSettingsUiState(
                groups = listOf(group), expandedGroupId = group.id, isAutoSelectMode = true,
            ),
        )
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val chain = mockk<ByeDpiChainViewModel>(relaxed = true)
        every { model.state } returns state
        every { chain.state } returns MutableStateFlow(ByeDpiChainState(available = true, idle = true))
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 720.dp).testTag("singbox_import_screen")) {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chain)
                }
            }
        }
        val viewport = compose.onNodeWithTag("singbox_import_screen").assertIsDisplayed()
        compose.onNodeWithTag("singbox_auto_mode_item").assertIsSelected()
        compose.onNodeWithText("Fixture subscription").assertIsDisplayed()
        compose.onNodeWithText("Refresh error: network error").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-failed-group-360.png") }
    }

    private fun addIdleDiagnostic(failure: AppNotIdleException, state: SingboxSettingsUiState) {
        if (System.getenv("GITHUB_ACTIONS") != "true") return
        try {
            val details = compose.runOnUiThread {
                val dialog = ShadowDialog.getLatestDialog()
                val window = dialog?.window
                val roots = listOfNotNull(compose.activity.window.decorView, window?.decorView)
                buildString {
                    append("subscription idle diagnostic: menu=${state.showAddMenu} dialog=${state.showAddGroupDialog}")
                    append(" showing=${dialog?.isShowing}")
                    append(" window=${window?.attributes?.width}x${window?.attributes?.height}")
                    var remaining = 0
                    fun record(node: View, depth: Int) {
                        if (remaining-- <= 0) return
                        append("\n${" ".repeat(depth)}${node.javaClass.simpleName}")
                        append(" size=${node.width}x${node.height}")
                        append(" measured=${node.measuredWidth}x${node.measuredHeight}")
                        append(" layoutRequested=${node.isLayoutRequested} attached=${node.isAttachedToWindow}")
                        append(" visibility=${node.visibility}")
                        composeRootFlags(node)?.let { append(it) }
                        if (node is ViewGroup && depth < 8) {
                            for (i in 0 until minOf(node.childCount, 16)) record(node.getChildAt(i), depth + 1)
                        }
                    }
                    roots.forEachIndexed { index, root ->
                        append("\nroot[$index]")
                        remaining = 32
                        record(root, 0)
                    }
                }
            }
            failure.addSuppressed(AssertionError(details))
        } catch (diagnosticFailure: Throwable) {
            failure.addSuppressed(AssertionError("Idle diagnostic failed: ${diagnosticFailure.javaClass.name}"))
        }
    }

    private fun composeRootFlags(view: View): String? {
        val root = view as? ViewRootForTest ?: return null
        return " pendingMeasureOrLayout=${root.hasPendingMeasureOrLayout}" +
            " lifecycleResumed=${root.isLifecycleInResumedState}"
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun finishDialogLayout(label: String) {
        compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            val window = requireNotNull(dialog.window)
            val decor = window.decorView
            val root = requireNotNull(findComposeRoot(decor))
            assertTrue("$label dialog must be showing", dialog.isShowing && root.view.isAttachedToWindow)
            val viewport = compose.activity.window.decorView
            root.view.requestLayout()
            decor.measure(
                dialogMeasureSpec(viewport.width, window.attributes.width),
                dialogMeasureSpec(viewport.height, window.attributes.height),
            )
            decor.layout(decor.left, decor.top, decor.left + decor.measuredWidth, decor.top + decor.measuredHeight)
            root.measureAndLayoutForTest()
            assertTrue("$label dialog must have content bounds", root.view.width > 0 && root.view.height > 0)
            decor.drawToBitmap().recycle()
            if (root.hasPendingMeasureOrLayout) root.measureAndLayoutForTest()
            assertFalse("$label dialog must finish layout before semantics assertions", root.hasPendingMeasureOrLayout)
        }
    }

    private fun dialogMeasureSpec(available: Int, dimension: Int): Int {
        val parentSpec = View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.EXACTLY)
        return ViewGroup.getChildMeasureSpec(parentSpec, 0, dimension)
    }

    private fun findComposeRoot(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view !is ViewGroup) return null
        for (index in 0 until view.childCount) {
            findComposeRoot(view.getChildAt(index))?.let { return it }
        }
        return null
    }
}
