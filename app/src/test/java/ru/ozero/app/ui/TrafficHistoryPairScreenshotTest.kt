package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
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
class TrafficHistoryPairScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
    private lateinit var oldLocale: Locale
    private lateinit var oldTimeZone: TimeZone

    @Before fun setLocale() {
        oldLocale = Locale.getDefault()
        oldTimeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ru-RU"))
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After fun cleanup() {
        rule.runOnUiThread { owner.viewModelStore.clear() }
        Locale.setDefault(oldLocale)
        TimeZone.setDefault(oldTimeZone)
    }

    @Test fun allHistoryUsesTheRealRouteAndShowsThePreparedSessions() {
        val rows = trafficPairRows().mapIndexed { index, row ->
            SessionStatsEntity(
                id = index.toLong() + 1, engineId = row[0], startedAt = row[1].toLong(),
                endedAt = row[1].toLong() + 60_000, durationMs = 60_000,
                rxBytes = row[2].toLong(), txBytes = row[3].toLong(),
                finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
            )
        }
        val dao = mockk<SessionStatsDao>(relaxed = true)
        every { dao.observeFrom(any()) } returns MutableStateFlow(emptyList())
        every { dao.observeAll() } returns MutableStateFlow(rows)
        val model = rule.runOnUiThread { TrafficStatsViewModel(dao) }
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(model))
        }
        rule.runOnUiThread { ViewModelProvider(owner, factory)[TrafficStatsViewModel::class.java] }
        var backs = 0
        val destination = RootNavigationDestination(
            screen = TopScreen.StatsHistory, onBack = { backs++ }, onConnectClick = {},
            onOpenEngineParams = {}, destinations = emptyMap(),
        )
        val main = mockk<MainViewModel>()
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                OzeroTheme { RootNavigationScreens(destination, main) }
            }
        }
        rule.onNodeWithTag(TrafficStatsTestTags.ROOT).assertIsDisplayed()
        rule.onNodeWithText("Статистика трафика").assertIsDisplayed()
        rule.onNodeWithText("0 сессий").assertIsDisplayed()
        rule.runOnIdle { assertEquals(TrafficTimeframe.WEEK, model.timeframe.value) }
        rule.onNodeWithTag("tf_all").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            model.sessions.value.size == 2 &&
                model.summary.value.sessionCount == 2 &&
                model.chartData.value.buckets.size >= 2
        }
        rule.runOnIdle {
            assertEquals(TrafficTimeframe.ALL, model.timeframe.value)
            assertEquals(3072L, model.summary.value.totalRx)
            assertEquals(1536L, model.summary.value.totalTx)
            assertEquals(setOf("WARP", "OPERA"), model.sessions.value.map { it.engineId }.toSet())
        }
        rule.onNodeWithText("2 сессий").assertIsDisplayed()
        rule.onNodeWithTag(TrafficStatsTestTags.CHART).assertIsDisplayed()
        val bounds = rule.onNodeWithTag(TrafficStatsTestTags.ROOT).fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "traffic-route-history-all-360.png") }
        rule.onNodeWithTag("traffic_stats_back").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    private fun trafficPairRows(): List<List<String>> {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "scripts/coverage/traffic-history-fixture.csv").isFile }
        return File(root, "scripts/coverage/traffic-history-fixture.csv").readLines().map { it.split(',') }
    }
}
