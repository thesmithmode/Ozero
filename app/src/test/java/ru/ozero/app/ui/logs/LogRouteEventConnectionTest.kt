package ru.ozero.app.ui.logs

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.singboxprocess.SingboxEngineService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class LogRouteEventConnectionTest {
    private val context = BindingContext()
    private val snapshots = RouteEventSnapshots()
    private val connection = LogRouteEventConnection(context, snapshots)

    @Test
    fun failedBindsReleaseTheDispatcherEvenWhenTheScreenClosesOffline() = runTest {
        repeat(3) {
            connection.poll()
            assertTrue(context.registrations.isEmpty())
        }
        connection.close()
        assertEquals(3, context.attempts)
        assertEquals(3, context.releases)
    }

    @Test
    fun earlyPermissionFailureWithoutRegistrationDoesNotStopRetrying() = runTest {
        context.denyBeforeRegistration = true
        connection.poll()
        context.denyBeforeRegistration = false
        context.available = true
        connection.poll()
        assertEquals(setOf(connection), context.registrations)
        connection.close()
        assertTrue(context.registrations.isEmpty())
        assertEquals(2, context.releases)
    }

    @Test
    fun transientDisconnectWaitsForReconnectButDeadBindingIsReleasedAndRebound() = runTest {
        val old = LocalPeer(arrayOf("invalid", "1|TCP|DIRECT|1|"))
        val fresh = LocalPeer(arrayOf("1|TCP|DIRECT|1|"), arrayOf("2|UDP|PROXY|2|"))
        context.available = true
        connection.poll()
        context.connect(old)
        connection.poll()
        assertEquals(listOf(RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 1)), snapshots.events.value)

        connection.onServiceDisconnected(context.component)
        connection.poll()
        assertTrue(snapshots.events.value.isEmpty())
        assertEquals(1, context.attempts)
        snapshots.beginClear(20)
        connection.onBindingDied(context.component)
        connection.poll()
        assertEquals(1, context.releases)
        assertEquals(2, context.attempts)
        context.connect(fresh)
        connection.poll()
        assertEquals(emptyList<Long>(), old.cutoffs)
        assertEquals(listOf(20L), fresh.cutoffs)
        assertEquals(listOf(RouteLogEvent(2, RouteNetwork.UDP, RoutePath.PROXY, 2)), snapshots.events.value)
        connection.close()
        assertTrue(snapshots.events.value.isEmpty())
        assertTrue(context.registrations.isEmpty())
        assertEquals(2, context.releases)
    }

    private class BindingContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val component = ComponentName(this, SingboxEngineService::class.java)
        val registrations = mutableSetOf<ServiceConnection>()
        var attempts = 0
        var releases = 0
        var available = false
        var denyBeforeRegistration = false

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            assertEquals(component, service.component)
            assertEquals(0, flags)
            attempts++
            if (denyBeforeRegistration) throw SecurityException("binding not allowed")
            registrations += conn
            return available
        }

        override fun unbindService(conn: ServiceConnection) {
            releases++
            require(registrations.remove(conn)) { "Service not registered" }
        }

        fun connect(peer: LocalPeer) {
            val binder = Binder().apply { attachInterface(peer, ISingboxEngineProcess.DESCRIPTOR) }
            registrations.single().onServiceConnected(component, binder)
        }
    }

    private class LocalPeer(
        private var rows: Array<String>,
        private val afterClear: Array<String> = emptyArray(),
    ) : ISingboxEngineProcess.Default() {
        val cutoffs = mutableListOf<Long>()

        override fun getRouteEvents(): Array<String> = rows

        override fun clearRouteEventsBefore(cutoffNanos: Long) {
            cutoffs += cutoffNanos
            rows = afterClear
        }
    }
}
