package ru.ozero.singboxprocess

import android.net.DnsResolver
import android.os.CancellationSignal
import android.system.ErrnoException
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidLocalDnsTransportTest {
    @Test
    fun `cancellation without an Android signal ignores a late DNS answer`() = runBlocking {
        lateinit var cancel: () -> Unit
        val delivered = mutableListOf<Int>()
        val failure = assertFailsWith<CancellationException> {
            awaitDnsCallback<Int>(
                start = { callback ->
                    cancel()
                    callback.onAnswer(10, 0)
                    cancel()
                },
                onAnswer = { answer, _ -> delivered.add(answer) },
                onErrno = { delivered.add(it) },
                registerCancellation = { cancel = it },
            )
        }
        assertEquals("DNS query cancelled", failure.message)
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `cancellation during registration does not start an Android DNS request`() = runBlocking {
        var started = false

        assertFailsWith<CancellationException> {
            awaitDnsCallback<Int>(
                start = { started = true },
                onAnswer = { _, _ -> error("unexpected answer") },
                onErrno = { error("unexpected errno") },
                registerCancellation = { it() },
            )
        }

        assertFalse(started)
    }

    @Test
    fun `synchronous startup failure prevents late answers and cancellation effects`() = runBlocking {
        val transportFailure = IllegalStateException("startup failed")
        val signal = mockk<CancellationSignal>(relaxed = true)
        var answers = 0
        lateinit var callback: DnsResolver.Callback<Int>
        lateinit var cancel: () -> Unit

        val failure = assertFailsWith<IllegalStateException> {
            awaitDnsCallback<Int>(
                start = {
                    callback = it
                    throw transportFailure
                },
                onAnswer = { _, _ -> answers++ },
                onErrno = { error("unexpected errno") },
                cancellation = signal,
                registerCancellation = { cancel = it },
            )
        }
        callback.onAnswer(1, 0)
        cancel()

        assertTrue(failure === transportFailure)
        assertEquals(0, answers)
        io.mockk.verify(exactly = 0) { signal.cancel() }
    }

    @Test
    fun `DNS exchange waits for delayed callback and applies success before returning`() {
        val callbackReady = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val successApplied = AtomicBoolean(false)
        val returned = AtomicBoolean(false)
        val worker = thread {
            runBlocking {
                awaitDnsCallback(
                    start = { callback ->
                        callbackReady.countDown()
                        thread {
                            releaseCallback.await()
                            callback.onAnswer(byteArrayOf(1), 0)
                        }
                    },
                    onAnswer = { _, _ -> successApplied.set(true) },
                    onErrno = {},
                )
            }
            returned.set(true)
        }

        assertTrue(callbackReady.await(5, TimeUnit.SECONDS))
        assertFalse(returned.get())
        releaseCallback.countDown()
        worker.join(1_000)

        assertTrue(successApplied.get())
        assertTrue(returned.get())
    }

    @Test
    fun `DNS lookup waits for delayed callback and applies addresses before returning`() {
        val releaseCallback = CountDownLatch(1)
        var addresses = ""
        val returned = AtomicBoolean(false)
        val worker = thread {
            runBlocking {
                awaitDnsCallback(
                    start = { callback ->
                        thread {
                            releaseCallback.await()
                            callback.onAnswer(listOf("192.0.2.1"), 0)
                        }
                    },
                    onAnswer = { answer, _ -> addresses = answer.joinToString("\n") },
                    onErrno = {},
                )
            }
            returned.set(true)
        }

        assertFalse(returned.get())
        releaseCallback.countDown()
        worker.join(1_000)

        assertEquals("192.0.2.1", addresses)
        assertTrue(returned.get())
    }

    @Test
    fun `ErrnoException reports errno and completes request`() = runBlocking {
        val expectedErrno = 13
        val error = mockk<DnsResolver.DnsException>()
        every { error.cause } returns mockk<Throwable>()

        var errno = 0

        awaitDnsCallback<ByteArray>(
            start = { it.onError(error) },
            onAnswer = { _, _ -> },
            onErrno = { errno = it },
            errnoExtractor = { expectedErrno },
        )

        assertEquals(expectedErrno, errno)
    }

    @Test
    fun `non errno DNS exception is propagated`() {
        val error = mockk<DnsResolver.DnsException>()
        every { error.cause } returns null

        assertFailsWith<DnsResolver.DnsException> {
            runBlocking {
                awaitDnsCallback<ByteArray>(
                    start = { it.onError(error) },
                    onAnswer = { _, _ -> },
                    onErrno = {},
                    errnoExtractor = { null },
                )
            }
        }
    }

    @Test
    fun `cancellation error race completes continuation once`() = runBlocking {
        val completions = AtomicInteger(0)
        val error = mockk<DnsResolver.DnsException>()
        every { error.cause } returns ErrnoException("cancel", 125)

        awaitDnsCallback<ByteArray>(
            start = { callback ->
                callback.onError(error)
                callback.onAnswer(byteArrayOf(2), 0)
            },
            onAnswer = { _, _ -> completions.incrementAndGet() },
            onErrno = { completions.incrementAndGet() },
        )

        assertEquals(1, completions.get())
    }

    @Test
    fun `cancellation signal releases every pending DNS wait`() = runBlocking {
        val started = CountDownLatch(100)
        val cancellations = ConcurrentLinkedQueue<() -> Unit>()
        val requests = List(100) {
            val cancellation = CancellationSignal()
            async(Dispatchers.Default) {
                assertFailsWith<CancellationException> {
                    awaitDnsCallback<ByteArray>(
                        start = {},
                        onAnswer = { _, _ -> },
                        onErrno = {},
                        cancellation = cancellation,
                        registerCancellation = { cancel ->
                            cancellations += cancel
                            started.countDown()
                        },
                    )
                }
                assertTrue(cancellation.isCanceled)
            }
        }

        assertTrue(started.await(5, TimeUnit.SECONDS))
        cancellations.forEach { it() }
        requests.awaitAll()
    }

    @Test
    fun `callback after cancellation is ignored`() = runBlocking {
        lateinit var callback: DnsResolver.Callback<ByteArray>
        lateinit var cancel: () -> Unit
        val answers = AtomicInteger(0)
        val registered = CountDownLatch(2)
        val request = async(Dispatchers.Default) {
            assertFailsWith<CancellationException> {
                awaitDnsCallback<ByteArray>(
                    start = {
                        callback = it
                        registered.countDown()
                    },
                    onAnswer = { _, _ -> answers.incrementAndGet() },
                    onErrno = {},
                    cancellation = CancellationSignal(),
                    registerCancellation = {
                        cancel = it
                        registered.countDown()
                    },
                )
            }
        }

        assertTrue(registered.await(5, TimeUnit.SECONDS))
        cancel()
        callback.onAnswer(byteArrayOf(1), 0)
        request.await()

        assertEquals(0, answers.get())
    }

    @Test
    fun `answer and cancellation race completes once`() = runBlocking {
        lateinit var callback: DnsResolver.Callback<ByteArray>
        lateinit var cancel: () -> Unit
        val answers = AtomicInteger(0)
        val registered = CountDownLatch(2)
        val request = async(Dispatchers.Default) {
            runCatching {
                awaitDnsCallback<ByteArray>(
                    start = {
                        callback = it
                        registered.countDown()
                    },
                    onAnswer = { _, _ -> answers.incrementAndGet() },
                    onErrno = {},
                    cancellation = CancellationSignal(),
                    registerCancellation = {
                        cancel = it
                        registered.countDown()
                    },
                )
            }
        }

        assertTrue(registered.await(5, TimeUnit.SECONDS))
        val ready = CountDownLatch(1)
        val finished = CountDownLatch(2)
        thread {
            ready.await()
            cancel()
            finished.countDown()
        }
        thread {
            ready.await()
            callback.onAnswer(byteArrayOf(1), 0)
            finished.countDown()
        }
        ready.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        request.await()

        assertTrue(answers.get() in 0..1)
    }

    @Test
    fun `error and cancellation race completes once`() = runBlocking {
        lateinit var callback: DnsResolver.Callback<ByteArray>
        lateinit var cancel: () -> Unit
        val errnoCalls = AtomicInteger(0)
        val error = mockk<DnsResolver.DnsException>()
        every { error.cause } returns ErrnoException("race", 125)
        val registered = CountDownLatch(2)
        val request = async(Dispatchers.Default) {
            runCatching {
                awaitDnsCallback<ByteArray>(
                    start = {
                        callback = it
                        registered.countDown()
                    },
                    onAnswer = { _, _ -> },
                    onErrno = { errnoCalls.incrementAndGet() },
                    cancellation = CancellationSignal(),
                    registerCancellation = {
                        cancel = it
                        registered.countDown()
                    },
                )
            }
        }

        assertTrue(registered.await(5, TimeUnit.SECONDS))
        val ready = CountDownLatch(1)
        val finished = CountDownLatch(2)
        thread {
            ready.await()
            cancel()
            finished.countDown()
        }
        thread {
            ready.await()
            callback.onError(error)
            finished.countDown()
        }
        ready.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        request.await()

        assertTrue(errnoCalls.get() in 0..1)
    }

    @Test
    fun `answer failure wins over duplicate results and later cancellation`() = runBlocking {
        val seen = mutableListOf<String>()
        val signal = mockk<CancellationSignal>()
        lateinit var cancel: () -> Unit
        val dnsError = mockk<DnsResolver.DnsException>()
        every { dnsError.cause } returns null

        val thrown = assertFailsWith<IllegalStateException> {
            awaitDnsCallback<String>(
                start = { callback ->
                    callback.onAnswer("first", 3)
                    callback.onAnswer("second", 0)
                    callback.onError(dnsError)
                    cancel()
                },
                onAnswer = { answer, code ->
                    seen.add("$answer/$code")
                    error("delivery failed")
                },
                onErrno = { seen.add("errno=$it") },
                cancellation = signal,
                registerCancellation = { cancel = it },
            )
        }

        assertEquals("delivery failed", thrown.message)
        assertEquals(listOf("first/3"), seen)
        io.mockk.verify(exactly = 0) { signal.cancel() }
    }

    @Test
    fun `cancellation signal failure is propagated exactly once before a late answer`() = runBlocking {
        val signal = mockk<CancellationSignal>()
        every { signal.cancel() } throws IllegalStateException("cancel failed")
        lateinit var cancel: () -> Unit
        val delivered = mutableListOf<Int>()

        val failure = assertFailsWith<IllegalStateException> {
            awaitDnsCallback<Int>(
                start = { callback ->
                    cancel()
                    cancel()
                    callback.onAnswer(12, 0)
                },
                onAnswer = { answer, _ -> delivered.add(answer) },
                onErrno = { delivered.add(it) },
                cancellation = signal,
                registerCancellation = { cancel = it },
            )
        }

        assertEquals("cancel failed", failure.message)
        assertTrue(delivered.isEmpty())
        io.mockk.verify(exactly = 1) { signal.cancel() }
    }
}
