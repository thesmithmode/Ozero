package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UrnetworkSdkOwnershipTest {
    @Test
    fun activeWaitsForRelayCleanupAndPreventsRestart() {
        val ownership = UrnetworkSdkOwnership()
        val stopRequested = CountDownLatch(1)
        val relay = assertNotNull(ownership.tryAcquireRelay { stopRequested.countDown() })
        val acquired = CountDownLatch(1)
        val active = AtomicReference<AutoCloseable>()
        val worker = Thread {
            active.set(ownership.acquireActive())
            acquired.countDown()
        }
        worker.start()
        assertTrue(stopRequested.await(2, TimeUnit.SECONDS))
        assertNull(ownership.tryAcquireRelay {})
        assertFalse(acquired.await(50, TimeUnit.MILLISECONDS))
        relay.close()
        assertTrue(acquired.await(2, TimeUnit.SECONDS))
        assertNull(ownership.tryAcquireRelay {})
        active.get().close()
        worker.join(2_000)
        assertNotNull(ownership.tryAcquireRelay {}).close()
    }

    @Test
    fun interruptedWaitDoesNotTakeOwnership() {
        val ownership = UrnetworkSdkOwnership()
        val stopRequested = CountDownLatch(1)
        val relay = assertNotNull(ownership.tryAcquireRelay { stopRequested.countDown() })
        val interrupted = CountDownLatch(1)
        val worker = Thread {
            try {
                ownership.acquireActive().close()
            } catch (_: InterruptedException) {
                interrupted.countDown()
            }
        }
        worker.start()
        assertTrue(stopRequested.await(2, TimeUnit.SECONDS))
        worker.interrupt()
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
        relay.close()
        worker.join(2_000)
        assertNotNull(ownership.tryAcquireRelay {}).close()
    }
}
