package ru.ozero.engineurnetwork

import com.bringyour.sdk.Api
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.Subscription
import com.bringyour.sdk.SubscriptionBalanceResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class UrnetworkSubscriptionBalancePrivacyTest {
    @Test
    fun `SDK errors and balance values stay out of diagnostics`() = runTest {
        val messages = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val logger = object : PersistentLogger {
            override fun trace(tag: String, msg: String) {
                messages.add(msg)
            }

            override fun debug(tag: String, msg: String) {
                messages.add(msg)
            }

            override fun info(tag: String, msg: String) {
                messages.add(msg)
            }

            override fun warn(tag: String, msg: String, t: Throwable?) {
                messages.add(msg)
                if (t != null) errors.add(t)
            }

            override fun error(tag: String, msg: String, t: Throwable?) {
                messages.add(msg)
                if (t != null) errors.add(t)
            }
        }
        val previous = PersistentLoggers.instance
        PersistentLoggers.instance = logger
        try {
            val api = Api()
            val balance = UrnetworkSubscriptionBalance(
                AtomicReference<DeviceLocal?>(DeviceLocal(readApi = { api })),
                AtomicBoolean(true),
                AtomicLong(1),
                Mutex(),
            )
            api.balance = { throw IllegalStateException("sdk-secret-throw") }
            assertNull(balance.fetchSubscriptionBalance())
            api.balance = { it.result(null, Exception("sdk-secret-callback")) }
            assertNull(balance.fetchSubscriptionBalance())
            api.balance = {
                it.result(SubscriptionBalanceResult(40, 4, 62_345_678_901L, Subscription("plan", "store")), null)
            }
            val snapshot = balance.fetchSubscriptionBalance()!!
            assertEquals(40L, snapshot.balanceBytes)
            assertEquals(4L, snapshot.pendingBytes)
            assertEquals(62_345_678_901L, snapshot.startBalanceBytes)
            assertEquals(62_345_678_857L, snapshot.usedBytes)
            assertEquals("plan", snapshot.plan)
            assertEquals("store", snapshot.store)
            assertEquals(
                listOf(
                    "subscriptionBalance threw",
                    "subscriptionBalance timeout or unavailable",
                    "subscriptionBalance callback failed",
                    "subscriptionBalance timeout or unavailable",
                    "subscriptionBalance quota threshold exceeded",
                ),
                messages,
            )
            assertTrue(errors.isEmpty())
            val logs = messages.joinToString("\n")
            listOf("sdk-secret-throw", "sdk-secret-callback", "62345678901", "62.3").forEach {
                assertTrue("Sensitive value in logs: $it", !logs.contains(it))
            }
        } finally {
            PersistentLoggers.instance = previous
        }
    }
}
