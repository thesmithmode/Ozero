package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class DesktopSubscriptionExpandTest {
    @Test
    fun `opening a group already refreshing does not queue a retry after cancellation`() {
        val remote = DesktopSubscriptionGroup("remote", "Remote", "https://example.test/sub")
        val pending = DesktopPendingGroupRefresh()
        pending.onToggle(null, remote, refreshingId = "remote")
        assertEquals(null, pending.take("remote", listOf(remote), false, refreshingId = "remote"))
        assertEquals(null, pending.take("remote", listOf(remote), true, refreshingId = null))
    }

    @Test
    fun `starting refresh for a queued group removes its deferred request`() {
        val remote = DesktopSubscriptionGroup("remote", "Remote", "https://example.test/sub")
        val pending = DesktopPendingGroupRefresh()
        pending.onToggle(null, remote, refreshingId = "other")
        assertEquals(null, pending.take("remote", listOf(remote), false, refreshingId = "other"))
        assertEquals(null, pending.take("remote", listOf(remote), false, refreshingId = "remote"))
        assertEquals(null, pending.take("remote", listOf(remote), true, refreshingId = null))
    }

    @Test
    fun `cancelling a started refresh clears its queue even before the next effect`() {
        val remote = DesktopSubscriptionGroup("remote", "Remote", "https://example.test/sub")
        val pending = DesktopPendingGroupRefresh()
        pending.onToggle(null, remote, refreshingId = "other")
        pending.discardIfRefreshing("remote")
        assertEquals(null, pending.take("remote", listOf(remote), true, refreshingId = null))
    }

    @Test
    fun `refreshing another group preserves the deferred request`() {
        val remote = DesktopSubscriptionGroup("remote", "Remote", "https://example.test/sub")
        val pending = DesktopPendingGroupRefresh()
        pending.onToggle(null, remote, refreshingId = "other")
        assertEquals(null, pending.take("remote", listOf(remote), false, refreshingId = "other"))
        assertEquals("remote", pending.take("remote", listOf(remote), true, refreshingId = null))
    }

    @Test
    fun `manual refresh all consumes deferred request but automatic refresh preserves it`() {
        val remote = DesktopSubscriptionGroup("remote", "Remote", "https://example.test/sub")
        val pending = DesktopPendingGroupRefresh()
        pending.onToggle(null, remote, refreshingId = ALL_SUBSCRIPTIONS_REFRESH_ID)
        assertEquals(null, pending.take("remote", listOf(remote), true, refreshingId = null))
        pending.onToggle(null, remote, refreshingId = AUTO_SUBSCRIPTIONS_REFRESH_ID)
        assertEquals(null, pending.take("remote", listOf(remote), false, refreshingId = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        assertEquals(null, pending.take("remote", listOf(remote), false, refreshingId = ALL_SUBSCRIPTIONS_REFRESH_ID))
        assertEquals(null, pending.take("remote", listOf(remote), true, refreshingId = null))
        pending.onToggle(null, remote, refreshingId = AUTO_SUBSCRIPTIONS_REFRESH_ID)
        assertEquals("remote", pending.take("remote", listOf(remote), true, refreshingId = null))
    }

    @Test
    fun `opening an empty remote group requests refresh while collapse and local groups do not`() {
        val remote = DesktopSubscriptionGroup("remote", "Remote", "https://example.test/sub")
        val local = DesktopSubscriptionGroup("local", "Local", "")
        assertEquals("remote", emptyRemoteGroupToRefresh(null, remote, true))
        assertEquals(null, emptyRemoteGroupToRefresh("remote", remote, true))
        assertEquals(null, emptyRemoteGroupToRefresh(null, local, true))
        assertEquals(null, emptyRemoteGroupToRefresh(null, remote, false))
        val loaded = remote.copy(profiles = listOf(DesktopSubscriptionProfile("p", "Profile", "{}")))
        assertEquals(null, emptyRemoteGroupToRefresh(null, loaded, true))
    }

    @Test
    fun `busy refresh is deferred and requested only once when access returns`() {
        val remote = DesktopSubscriptionGroup("remote", "Remote", "https://example.test/sub")
        val pending = DesktopPendingGroupRefresh()
        pending.onToggle(null, remote)
        assertEquals(null, pending.take("remote", listOf(remote), false))
        assertEquals("remote", pending.take("remote", listOf(remote), true))
        assertEquals(null, pending.take("remote", listOf(remote), false))
        assertEquals(null, pending.take("remote", listOf(remote), true))
    }

    @Test
    fun `closing deleting or loading a group cancels its deferred refresh`() {
        val remote = DesktopSubscriptionGroup("remote", "Remote", "https://example.test/sub")
        val pending = DesktopPendingGroupRefresh()
        pending.onToggle(null, remote)
        pending.onToggle("remote", remote)
        assertEquals(null, pending.take(null, listOf(remote), true))
        pending.onToggle(null, remote)
        assertEquals(null, pending.take("remote", emptyList(), true))
        pending.onToggle(null, remote)
        val loaded = remote.copy(profiles = listOf(DesktopSubscriptionProfile("p", "Profile", "{}")))
        assertEquals(null, pending.take("remote", listOf(loaded), true))
    }

    @Test
    fun `opening another group replaces the deferred request`() {
        val first = DesktopSubscriptionGroup("first", "First", "https://example.test/first")
        val second = DesktopSubscriptionGroup("second", "Second", "https://example.test/second")
        val pending = DesktopPendingGroupRefresh()
        pending.onToggle(null, first)
        pending.onToggle("first", second)
        assertEquals("second", pending.take("second", listOf(first, second), true))
        assertEquals(null, pending.take("second", listOf(first, second), true))
    }
}
