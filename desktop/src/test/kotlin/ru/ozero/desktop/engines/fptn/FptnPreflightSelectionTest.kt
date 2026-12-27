package ru.ozero.desktop.engines.fptn

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FptnPreflightSelectionTest {
    @Test
    fun `first authenticated candidate wins and batch is closed before cleanup`() {
        val started = CountDownLatch(2)
        var cleaned = false
        val result = selectFptnPreflight(
            listOf(1, 2), true, { false },
            authenticate = { candidate, timeout, gate ->
                assertEquals(10_000L, timeout)
                started.countDown()
                assertTrue(started.await(2, TimeUnit.SECONDS))
                if (candidate == 1) {
                    while (!gate.closed) Thread.yield()
                    throw CancellationException()
                }
                candidate
            },
            finishBatch = { winner, gate ->
                assertTrue(gate.closed)
                assertEquals(2, winner)
                cleaned = true
            },
        )
        assertEquals(2, result)
        assertTrue(cleaned)
    }

    @Test
    fun `auto uses batches of sixteen and retries the complete list once`() {
        val attempts = AtomicInteger()
        val concurrent = AtomicInteger()
        val peak = AtomicInteger()
        val gateFirstBatch = CountDownLatch(16)
        val result = selectFptnPreflight(
            (1..17).toList(), true, { false },
            authenticate = { candidate, _, _ ->
                val active = concurrent.incrementAndGet()
                peak.updateAndGet { maxOf(it, active) }
                val number = attempts.incrementAndGet()
                if (number <= 16) {
                    gateFirstBatch.countDown()
                    assertTrue(gateFirstBatch.await(2, TimeUnit.SECONDS))
                }
                concurrent.decrementAndGet()
                if (number <= 17) throw FptnRetryableEndpointFailure("unavailable")
                candidate
            },
            finishBatch = { _, _ -> },
        )
        assertTrue(result in 1..16)
        assertTrue(attempts.get() >= 18)
        assertEquals(16, peak.get())
    }

    @Test
    fun `manual mode retries only the selected server and uses manual timeout`() {
        val seen = mutableListOf<Pair<Int, Long>>()
        val result = selectFptnPreflight(
            listOf(4), false, { false },
            authenticate = { candidate, timeout, _ ->
                synchronized(seen) { seen.add(candidate to timeout) }
                if (seen.size == 1) throw FptnRetryableEndpointFailure("unavailable")
                candidate
            },
            finishBatch = { _, _ -> },
        )
        assertEquals(4, result)
        assertEquals(listOf(4 to 15_000L, 4 to 15_000L), seen)
    }

    @Test
    fun `rejected credential waits for all candidates and stops after the pass`() {
        val attempts = AtomicInteger()
        assertThrows(FptnCredentialRejected::class.java) {
            selectFptnPreflight(
                listOf(1, 2, 3), true, { false },
                authenticate = { candidate, _, _ ->
                    attempts.incrementAndGet()
                    if (candidate == 1) throw FptnCredentialRejected()
                    throw FptnRetryableEndpointFailure("unavailable")
                },
                finishBatch = { _, _ -> },
            )
        }
        assertEquals(3, attempts.get())
    }

    @Test
    fun `successful candidate wins over a rejected credential`() {
        val rejected = CountDownLatch(1)
        val result = selectFptnPreflight(
            listOf(1, 2), true, { false },
            authenticate = { candidate, _, _ ->
                if (candidate == 1) {
                    rejected.countDown()
                    throw FptnCredentialRejected()
                }
                assertTrue(rejected.await(2, TimeUnit.SECONDS))
                candidate
            },
            finishBatch = { _, _ -> },
        )
        assertEquals(2, result)
    }

    @Test
    fun `cancellation closes the gate and cleans all attempts`() {
        val cancelled = AtomicBoolean(false)
        var cleaned = false
        assertThrows(CancellationException::class.java) {
            selectFptnPreflight(
                listOf(1), true, { cancelled.get() },
                authenticate = { _, _, gate ->
                    cancelled.set(true)
                    while (!gate.closed) Thread.yield()
                    1
                },
                finishBatch = { winner, gate ->
                    assertEquals(null, winner)
                    assertTrue(gate.closed)
                    cleaned = true
                },
            )
        }
        assertTrue(cleaned)
    }

    @Test
    fun `late work cannot enter a closed batch`() {
        val gate = FptnPreflightGate()
        gate.close()
        var entered = false
        assertThrows(CancellationException::class.java) { gate.enter { entered = true } }
        assertFalse(entered)
    }
}
