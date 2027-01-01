package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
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
import ru.ozero.app.ui.settings.engines.openAndCheckSingboxImportMenu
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
    fun emptyScreenAndImportMenu() {
        setupImportScreen()
        val viewport = compose.onNodeWithTag("singbox_import_screen").assertIsDisplayed()
        compose.onNodeWithTag("singbox_auto_mode_item").assertDoesNotExist()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-empty-360.png") }
        phase("import menu")
        val menu = compose.openAndCheckSingboxImportMenu()
        val manualItem = compose.onNodeWithText("Add links manually").getBoundsInRoot()
        assertEquals(147.dp, manualItem.right - manualItem.left)
        saveSingboxStateScreenshot(compose, menu, "import-menu")
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun emptyScreenAndImportDialogs() {
        val (state, model) = setupImportScreen()
        compose.onNodeWithTag("singbox_add_button").performClick()
        compose.onNodeWithText("Add subscription").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        phase("open subscription")
        compose.onNodeWithText("Add subscription").performClick()
        compose.mainClock.advanceTimeBy(300)
        withDialogNaturalWidth("Subscription") {
            finishDialogLayout("Subscription")
            try {
                compose.onNodeWithText("New subscription").assertIsDisplayed()
            } catch (failure: AppNotIdleException) {
                addIdleDiagnostic(failure, state.value)
                throw failure
            }
            compose.onNodeWithTag("singbox_add_group_confirm").assertIsEnabled()
            saveSingboxStateScreenshot(compose, compose.onNode(isDialog()), "subscription-empty-dialog")
            fillSubscriptionDialog()
            phase("close subscription")
            compose.onNodeWithText("Cancel").performClick()
            compose.mainClock.advanceTimeBy(300)
        }
        verify(exactly = 1) { model.onAddGroupDialog(false) }
        phase("subscription closed")
        compose.onNodeWithText("New subscription").assertDoesNotExist()
        phase("reopen import menu")
        compose.onNodeWithTag("singbox_add_button").performClick()
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithText("Add links manually").assertIsDisplayed()
        phase("open manual links")
        compose.onNodeWithText("Add links manually").performClick()
        compose.mainClock.advanceTimeBy(300)
        withDialogNaturalWidth("Manual links") {
            finishDialogLayout("Manual links")
            compose.onNode(hasText("Add links manually") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            saveSingboxStateScreenshot(compose, compose.onNode(isDialog()), "manual-links-dialog")
            compose.onNodeWithText("Cancel").performClick()
            compose.mainClock.advanceTimeBy(300)
        }
        verify(exactly = 1) { model.onShowAddManualLinksDialog(false) }
    }

    @Test
    @Config(qualifiers = "ru-rRU-w360dp-h720dp-mdpi")
    fun largerRussianImportMenuExpandsWithoutLosingTheManualAction() {
        val (_, model) = setupImportScreen(fontScale = 1.3f)
        compose.onNodeWithTag("singbox_add_button").performClick()
        val manualItem = compose.onNodeWithText("Добавить ссылки вручную").assertIsDisplayed()
        val bounds = manualItem.getBoundsInRoot()
        assertTrue(bounds.right - bounds.left > 147.dp)
        manualItem.performClick()
        verify(exactly = 1) { model.onShowAddManualLinksDialog(true) }
    }

    private fun setupImportScreen(
        fontScale: Float? = null,
    ): Pair<MutableStateFlow<SingboxSettingsUiState>, SingboxEngineSettingsViewModel> {
        phase("setup")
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
            val density = LocalDensity.current
            val testDensity = fontScale?.let { Density(density.density, it) } ?: density
            CompositionLocalProvider(LocalDensity provides testDensity) {
                OzeroTheme {
                    Box(Modifier.size(360.dp, 720.dp).testTag("singbox_import_screen")) {
                        SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chain)
                    }
                }
            }
        }
        return state to model
    }

    private fun fillSubscriptionDialog() {
        phase("subscription name input")
        compose.onNodeWithTag("singbox_add_group_name").performTextInput("Fixture")
        compose.mainClock.advanceTimeByFrame()
        finishDialogLayout("Subscription name")
        phase("subscription url input")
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

    private fun phase(name: String) {
        if (System.getenv("GITHUB_ACTIONS") == "true") System.err.println("singbox import phase: $name")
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

    private fun withDialogNaturalWidth(label: String, block: () -> Unit) {
        val (window, originalWidth, originalHeight) = compose.runOnUiThread {
            drainReadyDialogTasks(label)
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            val window = requireNotNull(dialog.window)
            val decor = window.decorView
            val viewport = compose.activity.window.decorView
            val originalWidth = window.attributes.width
            val originalHeight = window.attributes.height
            decor.measure(
                dialogMeasureSpec(viewport.width, originalWidth),
                dialogMeasureSpec(viewport.height, originalHeight),
            )
            val naturalWidth = decor.measuredWidth
            assertTrue("$label dialog must have a positive width", naturalWidth > 0)
            phase("$label: hold natural width")
            window.setLayout(naturalWidth, originalHeight)
            Triple(window, originalWidth, originalHeight)
        }
        try {
            block()
        } finally {
            compose.runOnUiThread {
                phase("$label: restore window width")
                window.setLayout(originalWidth, originalHeight)
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun finishDialogLayout(label: String) {
        compose.runOnUiThread {
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            val window = requireNotNull(dialog.window)
            val decor = window.decorView
            val root = requireNotNull(findComposeRoot(decor))
            assertTrue("$label dialog must be showing", dialog.isShowing && root.view.isAttachedToWindow)
            val viewport = compose.activity.window.decorView
            val naturalWidth = window.attributes.width
            val widthSpec = dialogMeasureSpec(viewport.width, naturalWidth)
            val heightSpec = dialogMeasureSpec(viewport.height, window.attributes.height)
            phase("$label: idle looper")
            drainReadyDialogTasks(label)
            phase("$label: measure decor")
            root.view.requestLayout()
            decor.measure(
                widthSpec,
                heightSpec,
            )
            val measuredWidth = decor.measuredWidth
            val measuredHeight = decor.measuredHeight
            assertEquals("$label dialog natural width must remain stable", naturalWidth, measuredWidth)
            decor.layout(decor.left, decor.top, decor.left + decor.measuredWidth, decor.top + decor.measuredHeight)
            phase("$label: measure root")
            root.measureAndLayoutForTest()
            assertTrue("$label dialog must have content bounds", root.view.width > 0 && root.view.height > 0)
            phase("$label: draw")
            decor.drawToBitmap().recycle()
            phase("$label: finish layout")
            if (root.hasPendingMeasureOrLayout) {
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(measuredWidth, View.MeasureSpec.EXACTLY),
                    dialogMeasureSpec(viewport.height, window.attributes.height),
                )
                decor.layout(decor.left, decor.top, decor.left + decor.measuredWidth, decor.top + decor.measuredHeight)
            }
            assertEquals("$label dialog width must remain stable", measuredWidth, decor.measuredWidth)
            assertEquals("$label dialog height must remain stable", measuredHeight, decor.measuredHeight)
            assertFalse("$label dialog must finish layout before semantics assertions", root.hasPendingMeasureOrLayout)
        }
    }

    private fun drainReadyDialogTasks(label: String) {
        val looper = shadowOf(Looper.getMainLooper())
        repeat(1_000) {
            if (looper.isIdle) return
            looper.runOneTask()
        }
        check(looper.isIdle) { "$label dialog main looper still has ready tasks after 1000 messages" }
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
