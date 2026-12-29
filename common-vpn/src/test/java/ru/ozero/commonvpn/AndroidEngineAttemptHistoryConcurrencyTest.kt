package ru.ozero.commonvpn

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AndroidEngineAttemptHistoryConcurrencyTest {
    @Test
    fun `invalidation cannot pass the revision check before outcome is recorded`() {
        val history = AndroidEngineAttemptHistory.instance
        val executor = Executors.newSingleThreadExecutor()
        try {
            for (success in listOf(false, true)) {
                val network = Any()
                val revision = AndroidEngineAttemptHistory.revision()
                val checked = CountDownLatch(1)
                val invalidating = CountDownLatch(1)
                val invalidation = executor.submit {
                    check(checked.await(5, TimeUnit.SECONDS))
                    invalidating.countDown()
                    AndroidEngineAttemptHistory.invalidate()
                }

                history.recordIfCurrent(revision, {
                    val current = AndroidEngineAttemptHistory.revision()
                    assertTrue(Thread.holdsLock(history))
                    checked.countDown()
                    assertTrue(invalidating.await(5, TimeUnit.SECONDS))
                    current
                }, network, EngineId.BYEDPI, success)
                invalidation.get(5, TimeUnit.SECONDS)

                assertEquals(revision + 1, AndroidEngineAttemptHistory.revision())
                assertEquals(listOf(EngineId.BYEDPI), history.candidates(network, listOf(EngineId.BYEDPI)))
                assertNull(history.lastSucceeded(network))
            }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            AndroidEngineAttemptHistory.invalidate()
        }
    }
}
