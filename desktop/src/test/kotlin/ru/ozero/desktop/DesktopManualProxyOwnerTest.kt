package ru.ozero.desktop

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopSingboxShareLinkImporter
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopManualProxyOwnerTest {
    private val profile get() =
        DesktopSingboxShareLinkImporter.parse("""{"type":"tor","port":9050}""").profiles.single().profile

    @Test fun `endpoint is published only after verified start and withdrawn on failed recheck`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        runtime.duringStart = { assertNull(owner.snapshot().endpoint) }
        assertTrue(owner.start(profile))
        assertEquals(10818, owner.snapshot().endpoint?.port)
        runtime.verified = false
        assertFalse(owner.recheck())
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.FAILED, owner.snapshot().state)
    }

    @Test fun `cancel during start closes resources without publishing`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        runtime.duringStart = { owner.cancelStart() }
        assertFalse(owner.start(profile))
        assertTrue(runtime.closed)
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    @Test fun `stop during start requests cancellation without waiting for cleanup`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        runtime.duringStart = {
            assertFalse(owner.stop())
            assertEquals(1, runtime.cancellationRequests)
        }
        assertFalse(owner.start(profile))
        assertTrue(runtime.closed)
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    @Test fun `network change during start prevents publishing the old route`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        runtime.duringStart = { owner.networkChanged() }
        assertFalse(owner.start(profile))
        assertTrue(runtime.closed)
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    @Test fun `rejected commit closes verified resources without publishing`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertFalse(owner.start(profile) { false })
        assertTrue(runtime.closed)
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    @Test fun `network change withdraws endpoint until route is rechecked`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        owner.networkChanged()
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.ACTIVE_UNVERIFIED, owner.snapshot().state)
        assertTrue(owner.recheck())
        assertEquals(10818, owner.snapshot().endpoint?.port)
    }

    @Test fun `stale recheck cannot republish after another network change`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        runtime.duringRecheck = {
            entered.countDown()
            release.await()
        }
        val worker = Thread { owner.recheck() }
        worker.start()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        owner.networkChanged()
        release.countDown()
        worker.join(5000)
        assertNull(owner.snapshot().endpoint)
        assertEquals(State.ACTIVE_UNVERIFIED, owner.snapshot().state)
        assertTrue(owner.recheck())
    }

    @Test fun `failed close retains ownership for retry`() {
        val runtime = FakeRuntime()
        val owner = DesktopManualProxyOwner { runtime }
        assertTrue(owner.start(profile))
        runtime.failClose = true
        assertFalse(owner.stop())
        assertEquals(State.FAILED, owner.snapshot().state)
        assertNull(owner.snapshot().endpoint)
        runtime.failClose = false
        assertTrue(owner.stop())
        assertEquals(State.STOPPED, owner.snapshot().state)
    }

    private class FakeRuntime : DesktopManualProxyService {
        var duringStart: () -> Unit = {}
        var duringRecheck: () -> Unit = {}
        var verified = true
        var closed = false
        var failClose = false
        var cancellationRequests = 0
        override fun start(profile: SingboxDesktopProfile): Int {
            duringStart()
            return 10818
        }
        override fun recheck(): Boolean {
            duringRecheck()
            return verified
        }
        override fun cancelStart() {
            cancellationRequests++
        }
        override fun close() {
            check(!failClose)
            closed = true
        }
    }
}

class DesktopManualProxyAdmissionTest {
    @Test fun `proxy status uses the shared localized label`() {
        kotlin.test.assertEquals("main_proxy_endpoint_title", desktopHomeStatusKey("Локальный SOCKS5 запущен"))
    }

    @Test fun `automatic engine selection excludes a pinned local proxy`() {
        kotlin.test.assertFalse(desktopAutoMayUseSingbox(localProxy = true, automaticEngine = true))
        kotlin.test.assertTrue(desktopAutoMayUseSingbox(localProxy = false, automaticEngine = true))
        kotlin.test.assertTrue(desktopAutoMayUseSingbox(localProxy = true, automaticEngine = false))
    }

    @Test fun `local profiles require a manual singbox engine without chains`() {
        kotlin.test.assertTrue(desktopManualProxyAllowed("SINGBOX", false, false, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed(null, false, false, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed("WARP", false, false, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed("SINGBOX", true, false, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed("SINGBOX", false, true, false))
        kotlin.test.assertFalse(desktopManualProxyAllowed("SINGBOX", false, false, true))
    }
}
