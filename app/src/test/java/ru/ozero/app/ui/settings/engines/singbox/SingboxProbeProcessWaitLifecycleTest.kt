package ru.ozero.app.ui.settings.engines.singbox

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.ISingboxEngineProcess
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxProbeProcessWaitLifecycleTest {
    @Test
    fun cancellingWaitDoesNotKillBindingAndSubsequentTimeoutAndDeathAreObserved() = runTest {
        val context = mockk<Context>()
        val binder = mockk<IBinder>()
        val process = mockk<ISingboxEngineProcess>()
        val connection = slot<ServiceConnection>()
        val recipient = slot<IBinder.DeathRecipient>()
        val component = ComponentName("test", "probe")
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        every { context.bindService(any(), capture(connection), flags) } answers {
            connection.captured.onServiceConnected(component, binder)
            true
        }
        every { binder.queryLocalInterface(any()) } returns process
        justRun { binder.linkToDeath(capture(recipient), 0) }
        every { binder.unlinkToDeath(any(), 0) } returns true
        justRun { context.unbindService(any()) }
        val bindingOwner = SingboxProbeProcessBinding(context)
        val binding = checkNotNull(bindingOwner.bind())
        try {
            assertTrue(bindingOwner.waitWhileProcessAlive(binding, -1))
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
                bindingOwner.waitWhileProcessAlive(binding, 1_000)
            }
            assertFalse(cancelled.isCompleted)
            cancelled.cancelAndJoin()
            assertTrue(cancelled.isCancelled)
            assertFalse(binding.processDied.get())

            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                bindingOwner.waitWhileProcessAlive(binding, 1_000)
            }
            advanceTimeBy(999)
            runCurrent()
            assertFalse(waiting.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(waiting.await())

            connection.captured.onServiceDisconnected(component)
            assertFalse(bindingOwner.waitWhileProcessAlive(binding, 0))
            assertTrue(binding.processDeath.isCompleted)
        } finally {
            binder.unlinkToDeath(binding.deathRecipient, 0)
            context.unbindService(binding.connection)
        }
        verify(exactly = 1) { binder.unlinkToDeath(recipient.captured, 0) }
        verify(exactly = 1) { context.unbindService(connection.captured) }
    }
}
