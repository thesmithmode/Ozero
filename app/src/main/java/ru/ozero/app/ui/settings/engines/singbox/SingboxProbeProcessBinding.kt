package ru.ozero.app.ui.settings.engines.singbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.enginesingbox.RoutedProbeCancellation
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class SingboxProbeProcessBinding(private val context: Context) {
    fun bind(): Binding? {
        val latch = CountDownLatch(1)
        var process: ISingboxEngineProcess? = null
        var binder: IBinder? = null
        val processDied = AtomicBoolean(false)
        val processDeath = CompletableDeferred<Unit>()
        val probeCancellation = RoutedProbeCancellation()
        val markProcessDied = { operation: String ->
            if (processDied.compareAndSet(false, true)) {
                logProbeStateFailure(operation, "binder_death")
            }
            processDeath.complete(Unit)
            probeCancellation.cancel()
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                process = ISingboxEngineProcess.Stub.asInterface(service)
                binder = service
                latch.countDown()
            }

            override fun onNullBinding(name: ComponentName) {
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                process = null
                markProcessDied("onServiceDisconnected")
                latch.countDown()
            }

            override fun onBindingDied(name: ComponentName?) {
                process = null
                markProcessDied("onBindingDied")
                latch.countDown()
            }
        }
        val component = ComponentName(context, "ru.ozero.singboxprocess.SingboxProbeEngineService")
        val intent = Intent().apply { this.component = component }
        val bound = runCatching {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrElse {
            logProbeFailure("bindService", it)
            return null
        }
        if (!bound) {
            logProbeStateFailure("bindService", "bind_rejected")
            unbindProbeService(connection, "bindRejected")
            return null
        }
        if (!latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            logProbeStateFailure("bindService", "bind_timeout")
            unbindProbeService(connection, "bindTimeout")
            return null
        }
        val connectedProcess = process ?: run {
            logProbeStateFailure("bindService", "process_null")
            unbindProbeService(connection, "processNull")
            return null
        }
        val connectedBinder = binder ?: run {
            logProbeStateFailure("bindService", "binder_null")
            unbindProbeService(connection, "binderNull")
            return null
        }
        val recipient = linkDeathRecipient(connectedBinder, markProcessDied)
        return Binding(
            connectedProcess,
            connection,
            connectedBinder,
            recipient,
            processDied,
            processDeath,
            probeCancellation,
        )
    }

    private fun linkDeathRecipient(binder: IBinder, markProcessDied: (String) -> Unit): IBinder.DeathRecipient {
        val recipient = IBinder.DeathRecipient { markProcessDied("deathRecipient") }
        if (runCatching { binder.linkToDeath(recipient, 0) }.onFailure {
                logProbeFailure("linkToDeath", it)
            }.isFailure
        ) {
            markProcessDied("linkToDeath")
        }
        return recipient
    }

    private fun unbindProbeService(connection: ServiceConnection, operation: String) {
        runCatching { context.unbindService(connection) }.onFailure {
            logProbeFailure("unbindService.$operation", it)
        }
    }

    suspend fun waitWhileProcessAlive(binding: Binding, delayMs: Long): Boolean {
        if (binding.processDied.get()) return false
        if (delayMs <= 0L) return !binding.processDied.get()
        val died = withTimeoutOrNull(delayMs) {
            binding.processDeath.await()
            true
        } ?: false
        return !died
    }

    data class Binding(
        val process: ISingboxEngineProcess,
        val connection: ServiceConnection,
        val binder: IBinder,
        val deathRecipient: IBinder.DeathRecipient,
        val processDied: AtomicBoolean,
        val processDeath: CompletableDeferred<Unit>,
        val probeCancellation: RoutedProbeCancellation,
    )

    private companion object {
        const val BIND_TIMEOUT_MS = 5_000L
    }
}
