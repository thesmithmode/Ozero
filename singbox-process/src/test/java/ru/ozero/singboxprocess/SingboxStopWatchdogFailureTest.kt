package ru.ozero.singboxprocess

import android.os.Process
import android.os.SystemClock
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.ISingboxEngineProcess

class SingboxStopWatchdogFailureTest {
    @Test
    fun `a native stop exception without detail fails closed and disarms the watchdog`() {
        val service = SingboxEngineService()
        val api = service.onBind(null) as ISingboxEngineProcess
        val watchdog = CompletableFuture<Thread>()
        val release = CountDownLatch(1)
        mockkStatic(Process::class, SystemClock::class) {
            every { Process.myPid() } returns 427
            every { Process.killProcess(any()) } returns Unit
            every { SystemClock.sleep(5_000) } answers {
                watchdog.complete(Thread.currentThread())
                release.await(10, TimeUnit.SECONDS)
                Unit
            }
            mockkObject(SingboxRuntime) {
                coEvery { SingboxRuntime.stop(71L) } throws IOException()
                try {
                    assertFalse(api.stopAndWait(71L, 5_000))
                    coVerify(exactly = 1) { SingboxRuntime.stop(71L) }
                } finally {
                    release.countDown()
                    val thread = watchdog.get(5, TimeUnit.SECONDS)
                    thread.join(5_000)
                    assertFalse(thread.isAlive)
                }
                verify(exactly = 1) { Process.killProcess(427) }
            }
        }
    }
}
