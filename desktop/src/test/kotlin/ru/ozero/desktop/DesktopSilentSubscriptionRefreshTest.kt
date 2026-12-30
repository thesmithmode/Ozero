package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopPaths

internal class DesktopSilentSubscriptionRefreshTest : MainSubscriptionRefreshFixture() {
    @Test
    fun `automatic HTTP failure stays diagnostic and does not replace manual or independent errors`() {
        with(desktop) {
            val due = source.copy(url = "https://source.example/fail", autoUpdate = true, lastUpdated = 0)
            subscriptionGroups = listOf(due)
            subscriptionStore.save(subscriptionGroups)
            subscriptionError = "Manual failure"
            backgroundRefreshError.value = "Independent failure"
            SwingUtilities.invokeAndWait { refreshDueSubscriptions() }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals("http", subscriptionStore.load().single().lastRefreshErrorCode)
            assertEquals("Manual failure", subscriptionError)
            assertEquals("Independent failure", singboxSubscriptionState(null).backgroundRefreshError)
            assertTrue(subscriptionStore.load().single().lastAttemptAt > 0)
        }
    }

    @Test
    fun `automatic storage failure stays diagnostic without a visible refresh error`() {
        with(desktop) {
            val due = source.copy(autoUpdate = true, lastUpdated = 0, lastAttemptAt = 0)
            subscriptionGroups = listOf(due)
            subscriptionStore.save(subscriptionGroups)
            blockWrites(DesktopPaths.current.subscriptions()) {
                SwingUtilities.invokeAndWait { refreshDueSubscriptions() }
                awaitUi { refreshingSubscriptionId == null }
                assertNull(subscriptionError)
                assertNull(singboxSubscriptionState(null).backgroundRefreshError)
                assertTrue(unpersistedSubscriptionAttempts.containsKey(due.id))
                assertEquals(listOf(due), subscriptionGroups)
                SwingUtilities.invokeAndWait { refreshDueSubscriptions() }
                assertEquals(listOf(due.url), requests.toList())
            }
            assertEquals(listOf(due), subscriptionStore.load())
            runBlocking { diagnosticQueue.awaitPending() }
            assertTrue(desktopLogStore.readRecent().any { "Subscription refresh: save failed" in it })
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `overlapping manual and scheduled refreshes make one request`(automaticFirst: Boolean) {
        with(desktop) {
            val due = source.copy(autoUpdate = true, lastUpdated = 0, lastAttemptAt = 0)
            subscriptionGroups = listOf(due)
            subscriptionStore.save(subscriptionGroups)
            val gate = CountDownLatch(1)
            releaseResponse = gate
            try {
                SwingUtilities.invokeAndWait {
                    if (automaticFirst) refreshDueSubscriptions() else refreshSubscription(due.id, null)
                }
                assertTrue(requestEntered.await(5, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    if (automaticFirst) refreshSubscription(due.id, null) else refreshDueSubscriptions()
                }
                assertEquals(listOf(due.url), requests.toList())
            } finally {
                gate.countDown()
            }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals(listOf(due.url), requests.toList())
        }
    }
}
