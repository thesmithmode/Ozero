package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.DayBytes
import ru.ozero.app.urnetwork.UrnetworkSharedTrafficHistory
import ru.ozero.engineurnetwork.UrnetworkSdkBridge

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkSharedTrafficRecoveryTest {
    @get:Rule val rule = createComposeRule()

    private val bridge = Bridge()
    private val history = History()
    private lateinit var model: UrnetworkSharedTrafficViewModel
    private lateinit var view: View
    private val scale = mutableStateOf(1f)
    private var backs = 0
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val start = LocalDate.of(2026, 1, 25)

    @After
    fun stopSampling() {
        if (::model.isInitialized) model.viewModelScope.cancel()
    }

    private fun render() {
        rule.runOnUiThread { model = UrnetworkSharedTrafficViewModel(bridge, history) }
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme { UrnetworkSharedTrafficScreen(onBack = { backs++ }, viewModel = model) }
            }
        }
        rule.waitForIdle()
    }

    private fun peak(bytes: Long) =
        app.getString(R.string.urnetwork_shared_traffic_chart_peak, formatBytes(bytes))

    @Test
    fun failedCounterReadPreservesCachedHistoryAndRefreshRecoversTheTotal() {
        history.days = listOf(DayBytes(start, 1024L), DayBytes(start.plusDays(1), 0L))
        bridge.fail = true
        history.failWrite = true
        render()
        rule.onNodeWithTag(UrnetworkSharedTrafficTestTags.LOADING).assertDoesNotExist()
        rule.onNodeWithText(formatBytes(0L)).assertIsDisplayed()
        rule.onNodeWithText(peak(1024L)).assertIsDisplayed()
        assertTrue(history.records.isEmpty())

        rule.runOnIdle {
            bridge.fail = false
            history.failWrite = false
            bridge.unpaidBytes = 8192L
            history.days = history.days + DayBytes(start.plusDays(2), 4096L)
            model.refresh()
        }
        rule.onNodeWithText(peak(1024L)).assertDoesNotExist()
        rule.onNodeWithText(peak(4096L)).assertIsDisplayed()
        rule.onNodeWithText(formatBytes(8192L)).assertIsDisplayed()
        assertEquals(listOf(8192L), history.records)
        assertEquals(2, bridge.fetchTransferStatsCalls)
        rule.onAllNodes(hasClickAction()).onFirst()
            .assertContentDescriptionEquals(app.getString(R.string.settings_back)).performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun failedRefreshDoesNotRecordZeroAfterNonzeroSample() {
        history.days = listOf(DayBytes(start, 1024L))
        bridge.unpaidBytes = 8192L
        render()
        rule.onNodeWithText(formatBytes(8192L)).assertIsDisplayed()

        rule.runOnIdle {
            bridge.fail = true
            model.refresh()
        }
        rule.onNodeWithText(formatBytes(0L)).assertIsDisplayed()
        rule.onNodeWithText(peak(1024L)).assertIsDisplayed()
        assertEquals(listOf(8192L), history.records)

        rule.runOnIdle {
            bridge.fail = false
            bridge.unpaidBytes = 16384L
            model.refresh()
        }
        rule.onNodeWithText(formatBytes(16384L)).assertIsDisplayed()
        assertEquals(listOf(8192L, 16384L), history.records)
    }

    @Test
    fun wideTotalMovesBelowItsLabelWhenFontScaleIncreases() {
        bridge.unpaidBytes = 1_048_576L
        render()
        val title = rule.onNodeWithText(app.getString(R.string.urnetwork_shared_traffic_provided))
        val total = rule.onNodeWithText(formatBytes(bridge.unpaidBytes))
        assertTrue(title.fetchSemanticsNode().boundsInRoot.right < total.fetchSemanticsNode().boundsInRoot.left)
        rule.runOnIdle { scale.value = 1.5f }
        assertTrue(title.fetchSemanticsNode().boundsInRoot.bottom <= total.fetchSemanticsNode().boundsInRoot.top)
        rule.onNodeWithText(app.getString(R.string.urnetwork_shared_traffic_chart_empty)).assertIsDisplayed()
        rule.onNodeWithTag("urnetwork_shared_traffic_total").assertIsDisplayed()
    }

    @Test
    fun singleDayAndThirtyDayChartsRenderBarsAndResetToEmptyHistory() {
        history.days = listOf(DayBytes(start, 2048L))
        render()
        val format = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())
        rule.onAllNodesWithText(start.format(format)).assertCountEquals(2)
        rule.onNodeWithText(peak(2048L)).assertIsDisplayed()
        val singleBarPixels = countBarPixels()
        rule.runOnIdle {
            history.days = List(30) { DayBytes(start.plusDays(it.toLong()), it * 128L) }
            model.refresh()
        }
        rule.onNodeWithText(start.format(format)).assertIsDisplayed()
        rule.onNodeWithText(start.plusDays(29).format(format)).assertIsDisplayed()
        rule.onNodeWithText(peak(29L * 128)).assertIsDisplayed()
        val dailyBarPixels = countBarPixels()
        assertTrue(singleBarPixels > dailyBarPixels)
        rule.runOnIdle {
            history.clear()
            model.refresh()
        }
        rule.onNodeWithText(app.getString(R.string.urnetwork_shared_traffic_chart_empty)).assertIsDisplayed()
        rule.onNodeWithText(peak(29L * 128)).assertDoesNotExist()
        assertTrue(dailyBarPixels > countBarPixels())
    }

    private fun countBarPixels(): Int = rule.runOnIdle {
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        image.recycle()
        val color = OzeroPalette.Aqua.toArgb()
        pixels.count { it == color }
    }

    private class History : UrnetworkSharedTrafficHistory {
        var days = emptyList<DayBytes>()
        var failWrite = false
        val records = mutableListOf<Long>()
        override fun loadLast30Days(today: LocalDate) = days
        override fun record(cumulativeUnpaidBytes: Long, today: LocalDate) {
            check(!failWrite)
            records += cumulativeUnpaidBytes
        }
        override fun clear() {
            days = emptyList()
        }
    }

    private class Bridge : UrnetworkSdkBridge {
        var unpaidBytes = 0L
        var fail = false
        var fetchTransferStatsCalls = 0

        override suspend fun start(walletAddress: String, apiUrl: String, connectUrl: String, byClientJwt: String) =
            UrnetworkSdkBridge.StartResult.Success
        override suspend fun stop() = Unit
        override fun isRunning() = false
        override suspend fun attachTun(tunFd: Int) = UrnetworkSdkBridge.AttachResult.Success
        override fun connectTo(location: UrnetworkSdkBridge.LocationToken) = Unit
        override fun connectBestAvailable() = Unit
        override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? = null
        override fun openLocationsViewController(): com.bringyour.sdk.LocationsViewController? = null
        override fun setProvidePaused(paused: Boolean) = Unit
        override fun isProvidePaused() = false
        override fun peerCount() = 0
        override fun unpaidByteCount(): Long {
            check(!fail)
            return unpaidBytes
        }
        override fun fetchTransferStats() {
            fetchTransferStatsCalls++
            check(!fail)
        }
        override suspend fun fetchSubscriptionBalance() = null
    }
}
