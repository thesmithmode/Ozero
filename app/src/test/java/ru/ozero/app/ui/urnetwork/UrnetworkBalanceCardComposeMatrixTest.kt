package ru.ozero.app.ui.urnetwork

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkSdkBridge.SubscriptionBalanceSnapshot
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkBalanceCardComposeMatrixTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun `error empty and zero snapshot states choose the right card content`() {
        val state = mutableStateOf(UrnetworkBalanceState.INITIAL)
        composeRule.setContent { OzeroTheme { UrnetworkBalanceCard(state.value) } }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val emptyLabel = app.getString(R.string.urnetwork_balance_empty)
        val availableLabel = app.getString(R.string.urnetwork_balance_available)
        val usedLabel = app.getString(R.string.urnetwork_balance_used)
        val dailyLabel = app.getString(R.string.urnetwork_daily_allocation)
        val pendingLabel = app.getString(R.string.urnetwork_balance_pending)

        composeRule.onNodeWithText(emptyLabel).assertIsDisplayed()
        composeRule.runOnIdle { state.value = UrnetworkBalanceState(null, isLoading = true, lastError = "offline") }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_balance_error, "offline")).assertIsDisplayed()
        composeRule.onAllNodesWithText(emptyLabel).assertCountEquals(0)
        composeRule.runOnIdle {
            state.value = UrnetworkBalanceState(
                snapshot = SubscriptionBalanceSnapshot(5L, 0L, 5L, 0L, null, null),
                isLoading = false,
                lastError = "stale",
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_balance_error, "stale")).assertIsDisplayed()
        composeRule.onAllNodesWithText(availableLabel).assertCountEquals(0)

        composeRule.runOnIdle {
            state.value = UrnetworkBalanceState(
                snapshot = SubscriptionBalanceSnapshot(0L, 0L, -10L, 0L, null, null),
                isLoading = false,
                lastError = null,
            )
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(emptyLabel).assertCountEquals(0)
        composeRule.onAllNodesWithText(availableLabel).assertCountEquals(2)
        composeRule.onAllNodesWithText(usedLabel).assertCountEquals(2)
        composeRule.onNodeWithText(dailyLabel).assertIsDisplayed()
        composeRule.onAllNodesWithText(formatBytes(0L)).assertCountEquals(3)
        composeRule.onAllNodesWithText(pendingLabel).assertCountEquals(1)
        composeRule.onAllNodesWithText(app.getString(R.string.urnetwork_reliability_label, 0.0)).assertCountEquals(0)
    }

    @Test
    fun `balance details matrix shows positive traffic segments pending row and optional bonus rows`() {
        val state = mutableStateOf(UrnetworkBalanceState.INITIAL)
        composeRule.setContent { OzeroTheme { UrnetworkBalanceCard(state.value) } }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val gib = 1024L * 1024L * 1024L
        val snapshot = SubscriptionBalanceSnapshot(
            balanceBytes = gib,
            pendingBytes = gib / 4,
            startBalanceBytes = 3 * gib,
            usedBytes = 2 * gib,
            plan = "fixture",
            store = "fixture",
        )

        composeRule.runOnIdle {
            state.value = UrnetworkBalanceState(
                snapshot = snapshot,
                isLoading = false,
                lastError = null,
            )
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(app.getString(R.string.urnetwork_balance_available)).assertCountEquals(2)
        composeRule.onNodeWithText(formatBytes(gib)).assertIsDisplayed()
        composeRule.onAllNodesWithText(app.getString(R.string.urnetwork_balance_pending)).assertCountEquals(2)
        composeRule.onNodeWithText(formatBytes(gib / 4)).assertIsDisplayed()
        composeRule.onNodeWithText(formatBytes(2 * gib)).assertIsDisplayed()
        composeRule.onNodeWithText(formatBytes(3 * gib)).assertIsDisplayed()
        composeRule.onAllNodesWithText(app.getString(R.string.urnetwork_reliability_label, 0.0)).assertCountEquals(0)
        composeRule.onAllNodesWithText(app.getString(R.string.urnetwork_referrals_label, 0L)).assertCountEquals(0)

        composeRule.runOnIdle {
            state.value = UrnetworkBalanceState(
                snapshot = snapshot,
                isLoading = false,
                lastError = null,
                meanReliabilityWeight = 2.0,
                totalReferrals = 3L,
            )
        }
        composeRule.waitForIdle()
        val cappedBonusBytes = 100L * gib
        composeRule.onNodeWithText(formatBytes(gib + cappedBonusBytes)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_reliability_label, 200.0)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_reliability_bonus, 100.0)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_referrals_label, 3L)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_referral_bonus, 90L)).assertIsDisplayed()
    }

    @Test
    fun `reliability only metrics branch preserves an empty referrals row`() {
        val state = mutableStateOf(
            UrnetworkBalanceState(
                snapshot = SubscriptionBalanceSnapshot(100L, 0L, 100L, 0L, null, null),
                isLoading = false,
                lastError = null,
                meanReliabilityWeight = 0.25,
                totalReferrals = 0L,
            ),
        )
        composeRule.setContent { OzeroTheme { UrnetworkBalanceCard(state.value) } }
        val app = ApplicationProvider.getApplicationContext<Application>()

        composeRule.onNodeWithText(app.getString(R.string.urnetwork_reliability_label, 25.0)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_reliability_bonus, 25.0)).assertIsDisplayed()
        composeRule.onAllNodesWithText(app.getString(R.string.urnetwork_referrals_label, 0L)).assertCountEquals(0)
        composeRule.onAllNodesWithText(app.getString(R.string.urnetwork_referral_bonus, 0L)).assertCountEquals(0)
        assertEquals(25L * 1024L * 1024L * 1024L + 100L, state.value.availableBytes)
    }

    @Test
    fun `referral-only metrics show referral benefit without a reliability row`() {
        val state = UrnetworkBalanceState(
            snapshot = SubscriptionBalanceSnapshot(1_024L, 0L, 2_048L, 0L, null, null),
            isLoading = false,
            lastError = null,
            meanReliabilityWeight = 0.0,
            totalReferrals = 2L,
        )
        composeRule.setContent { OzeroTheme { UrnetworkBalanceCard(state) } }
        val app = ApplicationProvider.getApplicationContext<Application>()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_referrals_label, 2L)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_referral_bonus, 60L)).assertIsDisplayed()
        composeRule.onAllNodesWithText(app.getString(R.string.urnetwork_reliability_label, 0.0)).assertCountEquals(0)
        composeRule.onNodeWithText(formatBytes(1_024L)).assertIsDisplayed()
    }

    @Test
    fun `exhausted allowance preserves used and pending details until the next balance snapshot`() {
        val gib = 1_024L * 1_024L * 1_024L
        val exhausted = SubscriptionBalanceSnapshot(
            balanceBytes = 0L, pendingBytes = gib / 2, startBalanceBytes = 4 * gib,
            usedBytes = 2 * gib, plan = null, store = null,
        )
        val state = mutableStateOf(UrnetworkBalanceState(exhausted, isLoading = false, lastError = null))
        composeRule.setContent { OzeroTheme { UrnetworkBalanceCard(state.value) } }

        val app = ApplicationProvider.getApplicationContext<Application>()
        val available = app.getString(R.string.urnetwork_balance_available)
        val pending = app.getString(R.string.urnetwork_balance_pending)
        assertEquals(0L, state.value.availableBytes)
        composeRule.onAllNodesWithText(available).assertCountEquals(2)
        composeRule.onAllNodesWithText(pending).assertCountEquals(2)
        composeRule.onNodeWithText(formatBytes(0L)).assertIsDisplayed()
        composeRule.onNodeWithText(formatBytes(gib / 2)).assertIsDisplayed()
        composeRule.onNodeWithText(formatBytes(2 * gib)).assertIsDisplayed()

        composeRule.runOnIdle {
            state.value = state.value.copy(snapshot = exhausted.copy(balanceBytes = gib))
        }
        composeRule.waitForIdle()
        assertEquals(gib, state.value.availableBytes)
        composeRule.onAllNodesWithText(formatBytes(0L)).assertCountEquals(0)
        composeRule.onNodeWithText(formatBytes(gib)).assertIsDisplayed()
        composeRule.onNodeWithText(formatBytes(gib / 2)).assertIsDisplayed()
        composeRule.onNodeWithText(formatBytes(2 * gib)).assertIsDisplayed()
        composeRule.onAllNodesWithText(available).assertCountEquals(2)
        composeRule.onAllNodesWithText(pending).assertCountEquals(2)
    }
}
