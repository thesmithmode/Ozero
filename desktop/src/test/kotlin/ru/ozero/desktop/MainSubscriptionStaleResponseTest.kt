package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.dueDesktopSubscriptions

internal class MainSubscriptionStaleResponseTest : MainSubscriptionRefreshFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["single", "batch", "automatic"])
    fun `a late response cannot replace or delay a new source with the same id`(mode: String) {
        with(desktop) {
            val due = source.copy(autoUpdate = true, lastUpdated = 0)
            subscriptionGroups = listOf(due, other)
            subscriptionStore.save(subscriptionGroups)
            val replacement = due.copy(url = "https://source.example/new", profiles = emptyList(), serverCount = 0)
            val edited = listOf(replacement, other)
            val release = CountDownLatch(1)
            releaseResponse = release
            try {
                SwingUtilities.invokeAndWait {
                    when (mode) {
                        "automatic" -> refreshDueSubscriptions()
                        "batch" -> refreshSubscriptionBatch(listOf(due), "batch")
                        else -> refreshSubscription(due.id, null)
                    }
                }
                assertTrue(requestEntered.await(5, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    subscriptionStore.save(edited)
                    subscriptionGroups = edited
                    subscriptionError = "Current message"
                }
            } finally {
                release.countDown()
            }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals(edited, subscriptionGroups)
            assertEquals(edited, subscriptionStore.load())
            assertEquals("Current message", subscriptionError)
            assertTrue(unpersistedSubscriptionAttempts.isEmpty())
            val eligible = dueDesktopSubscriptions(edited, System.currentTimeMillis(), unpersistedSubscriptionAttempts)
            assertEquals(listOf(replacement), eligible)
        }
    }
}
