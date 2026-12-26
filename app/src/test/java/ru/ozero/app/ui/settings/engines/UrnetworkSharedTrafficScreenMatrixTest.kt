package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.DayBytes

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkSharedTrafficScreenMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `loading gate matrix distinguishes no-data from traffic and history`() {
        val initial = UiCase("loading with no history", true, 0L, emptyList(), true)
        val state = mutableStateOf(initial.toState())
        composeRule.setContent {
            OzeroTheme {
                UrnetworkSharedTrafficContent(state = state.value, onBack = {})
            }
        }

        val cases = listOf(
            initial,
            UiCase("loading with zero history rows", true, 0L, listOf(0L, 0L), true),
            UiCase("not loading with no history", false, 0L, emptyList(), false),
            UiCase("loading after a positive total", true, 1L, emptyList(), false),
            UiCase("loading with a positive daily row", true, 0L, listOf(0L, 1L), false),
            UiCase("loading with a recorded total and zero rows", true, 25L, listOf(0L), false),
        )

        cases.forEach { case ->
            composeRule.runOnIdle { state.value = case.toState() }
            composeRule.waitForIdle()
            if (case.expectLoading) {
                composeRule.onNodeWithTag(UrnetworkSharedTrafficTestTags.LOADING).assertIsDisplayed()
                composeRule.onAllNodesWithTag(UrnetworkSharedTrafficTestTags.CONTENT).assertCountEquals(0)
            } else {
                composeRule.onAllNodesWithTag(UrnetworkSharedTrafficTestTags.LOADING).assertCountEquals(0)
                composeRule.onNodeWithTag(UrnetworkSharedTrafficTestTags.CONTENT).assertIsDisplayed()
            }
        }
    }

    @Test
    fun `chart matrix shows empty state or dated peak and boundary labels`() {
        val state = mutableStateOf(UrnetworkSharedTrafficUiState(0L, false, emptyList()))
        composeRule.setContent {
            OzeroTheme {
                UrnetworkSharedTrafficContent(state = state.value, onBack = {})
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val emptyLabel = app.getString(R.string.urnetwork_shared_traffic_chart_empty)
        val peakDay = LocalDate.of(2026, 8, 10)
        val middleDay = peakDay.plusDays(1)
        val lastDay = peakDay.plusDays(2)
        val dateFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())

        val emptyStates = listOf(
            emptyList(),
            listOf(DayBytes(peakDay, 0L), DayBytes(lastDay, 0L)),
        )
        emptyStates.forEach { days ->
            composeRule.runOnIdle { state.value = UrnetworkSharedTrafficUiState(0L, false, days) }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(emptyLabel).assertIsDisplayed()
            composeRule
                .onAllNodesWithText(app.getString(R.string.urnetwork_shared_traffic_chart_peak, "1.0 МБ"))
                .assertCountEquals(0)
        }

        val populated = listOf(
            DayBytes(peakDay, 0L),
            DayBytes(middleDay, 1_048_576L),
            DayBytes(lastDay, 524_288L),
        )
        composeRule.runOnIdle { state.value = UrnetworkSharedTrafficUiState(1_048_576L, false, populated) }
        composeRule.waitForIdle()

        composeRule.onAllNodesWithText(emptyLabel).assertCountEquals(0)
        composeRule.onNodeWithText(
            app.getString(R.string.urnetwork_shared_traffic_chart_peak, formatBytes(1_048_576L)),
        ).assertIsDisplayed()
        composeRule.onNodeWithText(peakDay.format(dateFormatter)).assertIsDisplayed()
        composeRule.onNodeWithText(lastDay.format(dateFormatter)).assertIsDisplayed()
        composeRule.onNodeWithTag("urnetwork_shared_traffic_chart").assertIsDisplayed()
    }

    @Test
    fun `negative cached daily traffic still renders a bounded single-day chart`() {
        val date = LocalDate.of(2026, 8, 10)
        composeRule.setContent {
            OzeroTheme {
                UrnetworkSharedTrafficContent(
                    state = UrnetworkSharedTrafficUiState(0L, false, listOf(DayBytes(date, -1L))),
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithTag("urnetwork_shared_traffic_chart").assertIsDisplayed()
        val formatted = date.format(DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()))
        composeRule.onAllNodesWithText(formatted).assertCountEquals(2)
    }

    @Test
    fun `total formatting matrix keeps zero and unit boundaries visible`() {
        val state = mutableStateOf(UrnetworkSharedTrafficUiState(0L, false, emptyList()))
        composeRule.setContent {
            OzeroTheme {
                UrnetworkSharedTrafficContent(state = state.value, onBack = {})
            }
        }

        listOf(0L, 1L, 1_024L, 1_048_576L, 1_073_741_824L, Long.MAX_VALUE).forEach { bytes ->
            composeRule.runOnIdle {
                state.value = UrnetworkSharedTrafficUiState(bytes, false, emptyList())
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(formatBytes(bytes)).assertIsDisplayed()
        }
    }

    @Test
    fun `navigation control invokes back callback once`() {
        val backCalls = AtomicInteger()
        composeRule.setContent {
            OzeroTheme {
                UrnetworkSharedTrafficContent(
                    state = UrnetworkSharedTrafficUiState(0L, false, emptyList()),
                    onBack = { backCalls.incrementAndGet() },
                )
            }
        }

        composeRule.onNodeWithTag(UrnetworkSharedTrafficTestTags.CONTENT).assertIsDisplayed()
        composeRule.onAllNodes(hasClickAction()).onFirst().performClick()

        assertEquals(1, backCalls.get())
    }

    private fun UiCase.toState() = UrnetworkSharedTrafficUiState(
        unpaidBytes = unpaidBytes,
        isLoading = loading,
        dailyBytes = days.mapIndexed { index, bytes ->
            DayBytes(LocalDate.of(2026, 8, 1).plusDays(index.toLong()), bytes)
        },
    )

    private data class UiCase(
        val name: String,
        val loading: Boolean,
        val unpaidBytes: Long,
        val days: List<Long>,
        val expectLoading: Boolean,
    )
}
