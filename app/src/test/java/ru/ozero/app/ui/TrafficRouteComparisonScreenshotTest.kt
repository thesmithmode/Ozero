package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.stats.TrafficStatsTestTags
import ru.ozero.app.ui.stats.TrafficStatsViewModel
import ru.ozero.app.ui.stats.TrafficTimeframe
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corestorage.dao.SessionStatsDao
import ru.ozero.corestorage.entity.SessionStatsEntity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficRouteComparisonScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @After
    fun release() = rule.runOnUiThread { owner.viewModelStore.clear() }

    @Test
    fun emptyHistoryAt360Dp() {
        val stream = MutableStateFlow<List<SessionStatsEntity>>(emptyList())
        val dao = mockk<SessionStatsDao>(relaxed = true)
        every { dao.observeFrom(any()) } returns stream
        every { dao.observeAll() } returns stream
        val model = rule.runOnUiThread { TrafficStatsViewModel(dao) }
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(model))
        }
        rule.runOnUiThread { ViewModelProvider(owner, factory)[TrafficStatsViewModel::class.java] }
        val destination = RootNavigationDestination(
            screen = TopScreen.StatsHistory,
            onBack = {},
            onConnectClick = {},
            onOpenEngineParams = {},
            destinations = emptyMap(),
        )
        val main = mockk<MainViewModel>()
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                OzeroTheme { RootNavigationScreens(destination, main) }
            }
        }
        val viewport = rule.onNodeWithTag(TrafficStatsTestTags.ROOT).assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "traffic-route-empty-360.png") }
    }

    @Test
    @Config(qualifiers = "ru-w800dp-h1400dp-mdpi")
    fun historyRouteForwardsFiltersExpansionAndBack() {
        val now = System.currentTimeMillis()
        val stream = MutableStateFlow(
            listOf(
                SessionStatsEntity(
                    id = 1, engineId = "WARP", startedAt = now - 60_000, endedAt = now - 50_000,
                    durationMs = 10_000, rxBytes = 1024, txBytes = 512,
                    finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
                ),
                SessionStatsEntity(
                    id = 2, engineId = "OPERA", startedAt = now - 40_000, endedAt = now - 30_000,
                    durationMs = 10_000, rxBytes = 2048, txBytes = 1024,
                    finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
                ),
            ),
        )
        val dao = mockk<SessionStatsDao>(relaxed = true)
        every { dao.observeFrom(any()) } returns stream
        every { dao.observeAll() } returns stream
        coEvery { dao.deleteById(2L) } coAnswers {
            stream.value = stream.value.filterNot { it.id == 2L }
            1
        }
        val model = rule.runOnUiThread { TrafficStatsViewModel(dao) }
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(model))
        }
        rule.runOnUiThread { ViewModelProvider(owner, factory)[TrafficStatsViewModel::class.java] }
        var backs = 0
        val destination = RootNavigationDestination(
            screen = TopScreen.StatsHistory,
            onBack = { backs++ },
            onConnectClick = {},
            onOpenEngineParams = {},
            destinations = emptyMap(),
        )
        val main = mockk<MainViewModel>()
        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                OzeroTheme { RootNavigationScreens(destination, main) }
            }
        }
        rule.onNodeWithTag(TrafficStatsTestTags.ROOT).assertIsDisplayed()
        rule.onNodeWithTag("engine_filter_WARP").performClick()
        rule.runOnIdle {
            assertEquals(setOf("WARP"), model.engineFilter.value)
            assertEquals(listOf(1L), model.sessions.value.map { it.id })
        }
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("sessions_toggle"))
        rule.onNodeWithTag("sessions_toggle").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("delete_session_1"))
        rule.onNodeWithTag("delete_session_1").assertExists()
        rule.onNodeWithTag("delete_session_2").assertDoesNotExist()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("tf_week"))
        rule.onNodeWithTag("tf_week").performClick()
        rule.runOnIdle {
            assertEquals(TrafficTimeframe.WEEK, model.timeframe.value)
            assertEquals(emptySet<String>(), model.engineFilter.value)
        }
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("delete_session_1"))
        rule.onNodeWithTag("delete_session_1").assertExists()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("delete_session_2"))
        rule.onNodeWithTag("delete_session_2").assertExists().performClick()
        rule.onNodeWithTag("delete_session_2").assertDoesNotExist()
        rule.runOnIdle {
            coVerify(exactly = 1) { dao.deleteById(2L) }
            assertEquals(listOf(1L), model.sessions.value.map { it.id })
        }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.runOnIdle { assertEquals(1, backs) }
    }
}
