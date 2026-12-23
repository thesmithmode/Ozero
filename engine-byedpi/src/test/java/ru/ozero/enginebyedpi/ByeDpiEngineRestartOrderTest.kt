package ru.ozero.enginebyedpi

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult

class ByeDpiEngineRestartOrderTest {
    @BeforeEach
    fun useOfflineNativeLoader() {
        mockkObject(ByeDpiProxy.Companion)
        every { ByeDpiProxy.loadOnce() } just runs
        every { ByeDpiProxy.libraryLoaded } returns true
    }

    @AfterEach
    fun restoreNativeLoader() {
        unmockkObject(ByeDpiProxy.Companion)
    }

    @Test
    fun startStopsOldProxyBeforeLaunchingNew() = runBlocking {
        val firstEntered = CountDownLatch(1)
        val firstStop = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val secondStop = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val blockingProxy: ByeDpiProxy = mockk(relaxed = true)
        every { blockingProxy.startProxy(any()) } answers {
            if (firstEntered.count > 0) {
                events.add("first start")
                firstEntered.countDown()
                firstStop.await()
                events.add("first exit")
            } else {
                events.add("second start")
                secondEntered.countDown()
                secondStop.await()
            }
            0
        }
        every { blockingProxy.stopProxy() } answers {
            events.add("stop")
            firstStop.countDown()
            0
        }
        val eng = ByeDpiEngine(blockingProxy, socksProbe = { _, _, _ -> 1L }, portFreeChecker = { true })
        try {
            assertIs<StartResult.Success>(eng.start(EngineConfig.ByeDpi(socksPort = 1080)))
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            assertIs<StartResult.Success>(eng.start(EngineConfig.ByeDpi(socksPort = 1080)))
            assertTrue(secondEntered.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("first start", "stop", "first exit", "second start"), events.toList())
        } finally {
            firstStop.countDown()
            secondStop.countDown()
            eng.stop()
        }
    }
}
