package ru.ozero.desktop.settings

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopSubscriptionRefreshBatchTest {
    @Test
    fun `sorts profiles by normalized name while keeping source order disabled`() {
        val profiles = listOf(profile("z", name = "zeta"), profile("a", name = "ALPHA"), profile("b", name = "alpha"))

        assertEquals(profiles, sortDesktopSubscriptionProfiles(profiles, byName = false))
        assertEquals(listOf("a", "b", "z"), sortDesktopSubscriptionProfiles(profiles, byName = true).map { it.id })
    }

    @Test
    fun `refreshes every group in display order and retains previous data for failed refreshes`() = runBlocking {
        val second = group("second", order = 1, name = "Second", url = "https://second.example/sub")
            .copy(profiles = listOf(profile("previous-profile")))
        val first = group("first", order = 0, name = "First", url = "https://first.example/sub")
        val attemptTimes = mutableListOf<Long>()
        val attemptIds = mutableListOf<String>()

        val result = refreshDesktopSubscriptionBatch(listOf(second, first), attemptedAt = 1234L) { group, now ->
            attemptIds += group.id
            attemptTimes += now
            if (group.id == "second") {
                throw DesktopSubscriptionRefreshException("timeout", "failed")
            }
            group.copy(lastUpdated = now, lastAttemptAt = now, profiles = listOf(profile("new-profile")))
        }

        assertEquals(listOf("first", "second"), attemptIds)
        assertEquals(listOf(1234L, 1234L), attemptTimes)
        assertEquals(1234L, result.first().lastUpdated)
        assertEquals("timeout", result.last().lastRefreshErrorCode)
        assertEquals(1234L, result.last().lastAttemptAt)
        assertEquals(listOf(profile("previous-profile")), result.last().profiles)
    }

    @Test
    fun `propagates cancellation instead of reporting it as a refresh error`() {
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            runBlocking {
                refreshDesktopSubscriptionBatch(listOf(group("first", 0)), 1L) { _, _ ->
                    throw kotlinx.coroutines.CancellationException("cancelled")
                }
            }
        }
    }

    private fun group(
        id: String,
        order: Int,
        name: String = id,
        url: String = "https://$id.example/sub",
    ) = DesktopSubscriptionGroup(id = id, name = name, url = url, userOrder = order)

    private fun profile(id: String, name: String = id) = DesktopSubscriptionProfile(id = id, name = name, profileJson = "{}")
}
