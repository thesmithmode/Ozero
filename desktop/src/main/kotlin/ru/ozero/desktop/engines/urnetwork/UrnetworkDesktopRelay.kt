package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import ru.ozero.desktop.settings.DesktopPreferencesStore

internal interface UrnetworkRelayDevice : AutoCloseable {
    fun setProviding(enabled: Boolean)
}

/** Serializes relay startup, policy changes and cleanup on a single worker. */
internal class UrnetworkDesktopRelay(
    private val connected: () -> Boolean,
    private val policy: () -> Boolean,
    private val open: () -> UrnetworkRelayDevice,
    private val ownership: UrnetworkSdkOwnership = urNetworkSdkOwnership,
    private val pollMillis: Long = 250,
    private val policyMillis: Long = 10_000,
    private val policyTtlMillis: Long = 15_000,
    private val policyRevision: () -> Long = { DesktopPreferencesStore.revision() },
    private val observePreferences: (() -> Unit) -> AutoCloseable = { DesktopPreferencesStore.observeChanges(it) },
) {
    private val stopping = AtomicBoolean(false)
    private val preempted = AtomicBoolean(false)
    private val thread = Thread(::run, "ozero-urnetwork-relay").apply { isDaemon = true }
    private data class Observation(val allowed: Boolean, val revision: Long, val generation: Long, val expiresAt: Long)
    private val observation = AtomicReference<Observation?>(null)
    private val generation = AtomicLong()
    private val observing = AtomicBoolean(false)
    private val policyThread = Thread(::observePolicy, "ozero-urnetwork-relay-policy").apply { isDaemon = true }
    private val observerClosed = AtomicBoolean(false)
    private val observer = observePreferences {
        LockSupport.unpark(thread)
        LockSupport.unpark(policyThread)
    }
    private var cleanup: AutoCloseable? = null
    private var device: UrnetworkRelayDevice? = null
    private var lease: AutoCloseable? = null
    private var closing = false
    private var enabled = false
    private var retryAt = 0L

    fun start() {
        policyThread.start()
        thread.start()
    }

    fun stopAndClose(): Boolean {
        stopping.set(true)
        policyThread.interrupt()
        LockSupport.unpark(thread)
        thread.join(2_000)
        if (thread.isAlive) return false
        closeObserver()
        return cleanup == null && device == null && lease == null
    }

    private fun closeObserver() {
        if (observerClosed.compareAndSet(false, true)) observer.close()
    }

    private fun requestPreemption() {
        preempted.set(true)
        LockSupport.unpark(thread)
    }

    private fun isWanted(): Boolean =
        !stopping.get() && !preempted.get() && runCatching(connected).getOrDefault(false)

    private fun run() {
        while (true) {
            val now = System.nanoTime()
            if (!isWanted()) {
                closeResources()
                if (stopping.get() && resourcesClosed()) {
                    closeObserver()
                    return
                }
                preempted.set(false)
            } else if (closing || cleanup != null) {
                closeResources()
            } else if (device == null && (retryAt == 0L || now - retryAt >= 0)) {
                openRelay()
            } else if (device != null) {
                updateProviding(now)
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(pollMillis))
        }
    }

    private fun openRelay() {
        lease = ownership.tryAcquireRelay(::requestPreemption)
        if (lease != null) {
            try {
                device = open()
                generation.incrementAndGet()
                observing.set(true)
                LockSupport.unpark(policyThread)
            } catch (failure: Throwable) {
                cleanup = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
                closeResources()
                retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            }
        }
    }

    private fun updateProviding(now: Long) {
        val currentRevision = policyRevision()
        val sample = observation.get()
        val valid = sample != null && isCurrent(sample, currentRevision, now)
        val next = valid && sample!!.allowed
        try {
            if (next != enabled) device!!.setProviding(next)
            enabled = next
            if (enabled && (!isWanted() || currentRevision != policyRevision())) {
                device!!.setProviding(false)
                enabled = false
            }
        } catch (_: Throwable) {
            closeResources()
            retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        }
    }

    private fun resourcesClosed(): Boolean = cleanup == null && device == null && lease == null

    private fun isCurrent(sample: Observation, revision: Long, now: Long): Boolean {
        val matchingRevision = sample.revision == revision && revision != Long.MIN_VALUE
        val fresh = sample.generation == generation.get() && now - sample.expiresAt < 0
        return matchingRevision && fresh && isWanted()
    }

    private fun observePolicy() {
        while (!stopping.get()) {
            if (!observing.get()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(pollMillis))
                continue
            }
            val currentGeneration = generation.get()
            val currentRevision = policyRevision()
            val startedAt = System.nanoTime()
            val allowed = currentRevision != Long.MIN_VALUE && runCatching(policy).getOrDefault(false)
            if (stopping.get()) return
            if (observing.get() && generation.get() == currentGeneration) {
                observation.set(
                    Observation(
                        allowed, currentRevision, currentGeneration,
                        startedAt + TimeUnit.MILLISECONDS.toNanos(policyTtlMillis),
                    ),
                )
                LockSupport.unpark(thread)
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(policyMillis))
        }
    }

    private fun closeResources() {
        observing.set(false)
        generation.incrementAndGet()
        observation.set(null)
        closing = true
        try {
            cleanup?.close()
            cleanup = null
            device?.close()
            device = null
            enabled = false
            lease?.close()
            lease = null
            closing = false
        } catch (_: Throwable) {
            // Retain remaining owners and retry before allowing another SDK owner.
        }
    }
}
