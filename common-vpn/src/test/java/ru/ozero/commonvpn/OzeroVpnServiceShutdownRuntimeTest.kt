package ru.ozero.commonvpn

import android.content.Intent
import android.os.Looper
import android.os.ParcelFileDescriptor
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class OzeroVpnServiceShutdownRuntimeTest : OzeroVpnServiceRuntimeFixture() {

    @Test
    fun `onDestroy joins completed shutdown without repeating it`() {
        val service = preparedService()
        val coordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val router = mockk<RuntimeFailureRouter>(relaxed = true)
        val shutdownJob = Job().apply { complete() }
        service.setDependency("shutdownCoord", coordinator)
        service.setDependency("runtimeFailureRouter", router)
        service.setAtomicReference("shutdownJobRef", shutdownJob)
        service.setAtomicBoolean("stopping", false)
        service.destroyAndAwait()
        coVerify(exactly = 0) { coordinator.performShutdown(any()) }
        verify(exactly = 1) { router.unbind(any()) }
    }

    @Test
    fun `onDestroy finishes cleanup after a cancelled shutdown`() {
        val service = preparedService()
        val coordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val router = mockk<RuntimeFailureRouter>(relaxed = true)
        service.setDependency("shutdownCoord", coordinator)
        service.setDependency("runtimeFailureRouter", router)
        service.setAtomicReference("shutdownJobRef", Job().apply { cancel() })

        service.destroyAndAwait()
        service.onDestroy()

        coVerify(exactly = 1) { coordinator.performShutdown(false) }
        verify(exactly = 1) { router.unbind(any()) }
    }

    @Test
    fun `a service without ownership cannot stop or restart another runtime`() {
        val service = preparedService()
        val coordinator = mockk<ShutdownCoordinator>(relaxed = true)
        service.setDependency("shutdownCoord", coordinator)
        service.setAtomicBoolean("ownsRuntime", false)

        service.callRestartVpn()
        service.callStopVpn()
        assertTrue(service.getAtomicBoolean("stopping"))
        service.destroyAndAwait()
        service.callRestartVpn()
        service.callStopVpn()

        verify(exactly = 0) { coordinator.stopVpn(any()) }
        coVerify(exactly = 0) { coordinator.performShutdown(any()) }
        assertEquals(
            android.app.Service.START_NOT_STICKY,
            service.onStartCommand(Intent(OzeroVpnService.ACTION_START), 0, 98),
        )
    }

    @Test
    fun `onDestroy returns while shutdown is pending and releases resources after completion`() {
        val service = preparedService()
        val runtimeFailureRouter = mockk<RuntimeFailureRouter>(relaxed = true)
        val shutdownJob = Job()
        service.setDependency("shutdownCoord", mockk<ShutdownCoordinator>(relaxed = true))
        service.setDependency("runtimeFailureRouter", runtimeFailureRouter)
        service.setAtomicReference("shutdownJobRef", shutdownJob)

        service.onDestroy()
        try {
            verify(exactly = 0) { runtimeFailureRouter.unbind(any()) }
            service.onDestroy()
        } finally {
            shutdownJob.complete()
        }
        runBlocking { assertTrue(ServiceTeardownBarrier.awaitIdle(10_000)) }
        verify(exactly = 1) { runtimeFailureRouter.unbind(any()) }
    }

    @Test
    fun `onDestroy closes remaining tun fd after shutdown cleanup`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true)
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicReference("shutdownJobRef", Job().apply { complete() })
        service.setAtomicReference("tunFdRef", tunFd)

        service.destroyAndAwait()

        verify(exactly = 1) { tunFd.close() }
        assertEquals(null, service.getAtomicReference("tunFdRef"))
    }

    @Test
    fun `onDestroy performs shutdown when no shutdown job in flight`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicReference("shutdownJobRef", null)
        service.setAtomicBoolean("stopping", false)

        service.destroyAndAwait()

        coVerify(exactly = 1) { shutdownCoordinator.performShutdown(false) }
    }

    @Test
    fun `onDestroy performs shutdown for owned runtime even when stopping without a job`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicReference("shutdownJobRef", null)
        service.setAtomicBoolean("stopping", true)

        service.destroyAndAwait()

        coVerify(exactly = 1) { shutdownCoordinator.performShutdown(false) }
    }

    @Test
    fun `destroy and stop of a service waiting for ownership do not stop the runtime`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicBoolean("ownsRuntime", false)

        service.destroyAndAwait()
        service.onDestroy()
        service.callStopVpn()

        verify(exactly = 0) { shutdownCoordinator.stopVpn(any()) }
        coVerify(exactly = 0) { shutdownCoordinator.performShutdown(any()) }
    }

    @Test
    fun `onRevoke schedules delayed kill and closes tun fd`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val killedPids = mutableListOf<Int>()
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicReference("tunFdRef", tunFd)
        service.processKiller = ProcessKiller { pid -> killedPids.add(pid) }

        service.onRevoke()
        Shadows.shadowOf(Looper.getMainLooper()).runToEndOfTasks()

        verify(exactly = 1) { shutdownCoordinator.stopVpn() }
        verify(exactly = 1) { tunFd.close() }
        assertEquals(1, killedPids.size)
        assertEquals(android.os.Process.myPid(), killedPids.single())
    }

    @Test
    fun `onRevoke ignores close exceptions before killing own process`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val tunFd = mockk<ParcelFileDescriptor>()
        every { tunFd.close() } throws RuntimeException("close failed")
        val killedPids = mutableListOf<Int>()
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicReference("tunFdRef", tunFd)
        service.processKiller = ProcessKiller { pid -> killedPids.add(pid) }

        service.onRevoke()
        Shadows.shadowOf(Looper.getMainLooper()).runToEndOfTasks()

        verify(exactly = 1) { tunFd.close() }
        assertEquals(1, killedPids.size)
        assertEquals(android.os.Process.myPid(), killedPids.single())
    }

    @Test
    fun `onRevoke handles missing tun fd before killing own process`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val killedPids = mutableListOf<Int>()
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicReference("tunFdRef", null)
        service.processKiller = ProcessKiller { pid -> killedPids.add(pid) }

        service.onRevoke()
        Shadows.shadowOf(Looper.getMainLooper()).runToEndOfTasks()

        verify(exactly = 1) { shutdownCoordinator.stopVpn() }
        assertEquals(listOf(android.os.Process.myPid()), killedPids)
    }
}
