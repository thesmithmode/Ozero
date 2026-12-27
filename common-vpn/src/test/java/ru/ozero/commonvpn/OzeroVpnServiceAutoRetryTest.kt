package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import ru.ozero.enginescore.EngineId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class OzeroVpnServiceAutoRetryTest {
    @Test
    fun `stop or another start prevents claiming an auto retry`() {
        val sequence = mockk<StartSequenceCoordinator>()
        val service = serviceWith(sequence)

        service.flag("stopping").set(true)
        assertFalse(service.retry(EngineId.WARP))
        service.flag("stopping").set(false)
        service.flag("starting").set(true)
        assertFalse(service.retry(EngineId.WARP))

        verify(exactly = 0) { sequence.claimConfirmedFailure(any()) }
        assertTrue(service.flag("starting").get())
    }

    @Test
    fun `failure outside the current auto round releases start guard`() {
        val sequence = mockk<StartSequenceCoordinator>()
        every { sequence.claimConfirmedFailure(EngineId.WARP) } returns null
        val service = serviceWith(sequence)

        assertFalse(service.retry(EngineId.WARP))

        assertFalse(service.flag("starting").get())
        assertNull(service.startJob().get())
        verify(exactly = 1) { sequence.claimConfirmedFailure(EngineId.WARP) }
    }

    @Test
    fun `active start job is preserved and retry does not execute`() {
        val sequence = mockk<StartSequenceCoordinator>()
        val called = AtomicBoolean(false)
        val retry: suspend () -> Unit = { called.set(true) }
        every { sequence.claimConfirmedFailure(EngineId.WARP) } returns retry
        val service = serviceWith(sequence)
        val activeJob = Job()
        service.startJob().set(activeJob)

        assertFalse(service.retry(EngineId.WARP))

        assertSame(activeJob, service.startJob().get())
        assertFalse(service.flag("starting").get())
        assertFalse(called.get())
        activeJob.cancel()
    }

    @Test
    fun `confirmed auto retry holds the start guard until completion`() {
        val sequence = mockk<StartSequenceCoordinator>()
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val retry: suspend () -> Unit = {
            entered.countDown()
            release.await()
        }
        every { sequence.claimConfirmedFailure(EngineId.WARP) } returns retry
        val service = serviceWith(sequence)

        assertTrue(service.retry(EngineId.WARP))
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val job = checkNotNull(service.startJob().get())
        assertTrue(service.flag("starting").get())
        assertFalse(service.retry(EngineId.WARP))
        release.complete(Unit)
        runBlocking { job.join() }

        assertNull(service.startJob().get())
        assertFalse(service.flag("starting").get())
        verify(exactly = 1) { sequence.claimConfirmedFailure(EngineId.WARP) }
    }

    private fun serviceWith(sequence: StartSequenceCoordinator): OzeroVpnService =
        Robolectric.buildService(OzeroVpnService::class.java).get().also { service ->
            OzeroVpnService::class.java.getDeclaredField("startSequence\$delegate").apply {
                isAccessible = true
                set(service, lazy { sequence })
            }
        }

    private fun OzeroVpnService.retry(engine: EngineId): Boolean =
        OzeroVpnService::class.java.getDeclaredMethod("retryConfirmedFailure", EngineId::class.java).let {
            it.isAccessible = true
            it.invoke(this, engine) as Boolean
        }

    private fun OzeroVpnService.flag(name: String): AtomicBoolean =
        OzeroVpnService::class.java.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(this) as AtomicBoolean
        }

    @Suppress("UNCHECKED_CAST")
    private fun OzeroVpnService.startJob(): AtomicReference<Job?> =
        OzeroVpnService::class.java.getDeclaredField("startJobRef").let {
            it.isAccessible = true
            it.get(this) as AtomicReference<Job?>
        }
}
