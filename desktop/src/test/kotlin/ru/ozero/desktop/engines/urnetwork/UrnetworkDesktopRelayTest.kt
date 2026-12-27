package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UrnetworkDesktopRelayTest {
    @Test
    fun followsConnectionAndNetworkPolicy() {
        val connected = AtomicBoolean(false)
        val policy = AtomicBoolean(true)
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val enabled = AtomicBoolean(false)
        val relay = UrnetworkDesktopRelay(
            connected = connected::get,
            policy = policy::get,
            open = {
                started.countDown()
                object : UrnetworkRelayDevice {
                    override fun setProviding(value: Boolean) {
                        enabled.set(value)
                    }

                    override fun close() {
                        enabled.set(false)
                        stopped.countDown()
                    }
                }
            },
            ownership = UrnetworkSdkOwnership(), pollMillis = 5, policyMillis = 5,
        )
        relay.start()
        try {
            assertFalse(started.await(50, TimeUnit.MILLISECONDS))
            connected.set(true)
            assertTrue(started.await(2, TimeUnit.SECONDS))
            await { enabled.get() }
            policy.set(false)
            await { !enabled.get() }
            policy.set(true)
            await { enabled.get() }
            connected.set(false)
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
            assertFalse(enabled.get())
        } finally {
            assertTrue(relay.stopAndClose())
        }
    }

    @Test
    fun activeOwnerWaitsForFailedRelayCleanupToSucceed() {
        val connected = AtomicBoolean(true)
        val mayClose = AtomicBoolean(false)
        val closeAttempts = AtomicInteger()
        val started = CountDownLatch(1)
        val owner = UrnetworkSdkOwnership()
        val relay = UrnetworkDesktopRelay(
            connected = connected::get, policy = { true },
            open = {
                started.countDown()
                object : UrnetworkRelayDevice {
                    override fun setProviding(value: Boolean) = Unit
                    override fun close() {
                        closeAttempts.incrementAndGet()
                        check(mayClose.get())
                    }
                }
            },
            ownership = owner, pollMillis = 5, policyMillis = 5,
        )
        relay.start()
        val acquired = CountDownLatch(1)
        val worker = Thread { owner.acquireActive().use { acquired.countDown() } }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            worker.start()
            await { closeAttempts.get() > 0 }
            assertFalse(acquired.await(50, TimeUnit.MILLISECONDS))
            connected.set(false)
            mayClose.set(true)
            assertTrue(acquired.await(2, TimeUnit.SECONDS))
        } finally {
            connected.set(false)
            mayClose.set(true)
            assertTrue(relay.stopAndClose())
            worker.join(2_000)
        }
    }

    @Test
    fun disconnectedDuringStartupNeverEnablesProviding() {
        val connected = AtomicBoolean(true)
        val beginning = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val enabled = AtomicBoolean(false)
        val relay = UrnetworkDesktopRelay(
            connected = connected::get, policy = { true },
            open = {
                beginning.countDown()
                check(finish.await(2, TimeUnit.SECONDS))
                object : UrnetworkRelayDevice {
                    override fun setProviding(value: Boolean) {
                        enabled.set(value)
                    }

                    override fun close() {
                        closed.countDown()
                    }
                }
            },
            ownership = UrnetworkSdkOwnership(), pollMillis = 5, policyMillis = 5,
        )
        relay.start()
        try {
            assertTrue(beginning.await(2, TimeUnit.SECONDS))
            connected.set(false)
            finish.countDown()
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertFalse(enabled.get())
        } finally {
            finish.countDown()
            assertTrue(relay.stopAndClose())
        }
    }

    @Test
    fun expiredPolicyStopsProvidingWhileNextObservationHangs() {
        blockedPolicyScenario { _, _, enabled, _, _ -> await { !enabled.get() } }
    }

    @Test
    fun changedSettingsStopProvidingWhileObservationHangs() {
        blockedPolicyScenario { _, revision, enabled, _, _ ->
            revision.incrementAndGet()
            await { !enabled.get() }
        }
    }

    @Test
    fun disconnectClosesDeviceWhileObservationHangs() {
        blockedPolicyScenario { connected, _, _, closed, _ ->
            connected.set(false)
            assertTrue(closed.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun preemptionClosesDeviceWhileObservationHangs() {
        blockedPolicyScenario { _, _, _, closed, owner ->
            val acquired = CountDownLatch(1)
            val worker = Thread { owner.acquireActive().use { acquired.countDown() } }
            worker.start()
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertTrue(acquired.await(2, TimeUnit.SECONDS))
            worker.join(2_000)
        }
    }

    @Test
    fun staleObservationCannotReenableAfterSettingsChange() {
        val revision = AtomicLong(1)
        val calls = AtomicInteger()
        val secondStarted = CountDownLatch(1)
        val secondRelease = CountDownLatch(1)
        val thirdStarted = CountDownLatch(1)
        val thirdRelease = CountDownLatch(1)
        val enabled = AtomicBoolean(false)
        val relay = UrnetworkDesktopRelay(
            connected = { true }, policyRevision = revision::get,
            policy = {
                when (calls.incrementAndGet()) {
                    2 -> {
                        secondStarted.countDown()
                        secondRelease.await()
                    }
                    3 -> {
                        thirdStarted.countDown()
                        thirdRelease.await()
                    }
                }
                true
            },
            open = {
                object : UrnetworkRelayDevice {
                    override fun setProviding(value: Boolean) {
                        enabled.set(value)
                    }

                    override fun close() {
                        enabled.set(false)
                    }
                }
            },
            ownership = UrnetworkSdkOwnership(), pollMillis = 5, policyMillis = 30, policyTtlMillis = 500,
        )
        relay.start()
        try {
            await { enabled.get() }
            assertTrue(secondStarted.await(2, TimeUnit.SECONDS))
            revision.incrementAndGet()
            await { !enabled.get() }
            secondRelease.countDown()
            assertTrue(thirdStarted.await(2, TimeUnit.SECONDS))
            assertFalse(enabled.get())
        } finally {
            secondRelease.countDown()
            thirdRelease.countDown()
            assertTrue(relay.stopAndClose())
        }
    }

    @Test
    fun observerIsReleasedAfterDeferredCleanupSucceeds() {
        val started = CountDownLatch(1)
        val mayClose = AtomicBoolean(false)
        val observerClosed = CountDownLatch(1)
        val relay = UrnetworkDesktopRelay(
            connected = { true }, policy = { false },
            open = {
                started.countDown()
                object : UrnetworkRelayDevice {
                    override fun setProviding(value: Boolean) = Unit
                    override fun close() {
                        check(mayClose.get())
                    }
                }
            },
            ownership = UrnetworkSdkOwnership(), pollMillis = 5,
            observePreferences = { AutoCloseable { observerClosed.countDown() } },
        )
        relay.start()
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertFalse(relay.stopAndClose())
            assertFalse(observerClosed.await(50, TimeUnit.MILLISECONDS))
            mayClose.set(true)
            assertTrue(observerClosed.await(2, TimeUnit.SECONDS))
        } finally {
            mayClose.set(true)
            assertTrue(relay.stopAndClose())
        }
    }

    private fun blockedPolicyScenario(
        action: (AtomicBoolean, AtomicLong, AtomicBoolean, CountDownLatch, UrnetworkSdkOwnership) -> Unit,
    ) {
        val connected = AtomicBoolean(true)
        val revision = AtomicLong(1)
        val enabled = AtomicBoolean(false)
        val closed = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val owner = UrnetworkSdkOwnership()
        val relay = UrnetworkDesktopRelay(
            connected = connected::get,
            policy = {
                if (calls.incrementAndGet() > 1) {
                    blocked.countDown()
                    release.await()
                }
                true
            },
            open = {
                object : UrnetworkRelayDevice {
                    override fun setProviding(value: Boolean) {
                        enabled.set(value)
                    }

                    override fun close() {
                        enabled.set(false)
                        closed.countDown()
                    }
                }
            },
            ownership = owner, pollMillis = 5, policyMillis = 30,
            policyTtlMillis = 150, policyRevision = revision::get,
        )
        relay.start()
        try {
            await { enabled.get() }
            assertTrue(blocked.await(2, TimeUnit.SECONDS))
            action(connected, revision, enabled, closed, owner)
            release.countDown()
        } finally {
            connected.set(false)
            release.countDown()
            assertTrue(relay.stopAndClose())
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!condition() && System.nanoTime() < deadline) Thread.yield()
        assertTrue(condition())
    }
}
