package ru.ozero.desktop

import com.sun.jna.FunctionMapper
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.lang.ref.Reference
import java.net.NetworkInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.shareIn

internal object DesktopVpnNetworkChanges {
    internal val linuxMonitorCommand = listOf("ip", "monitor", "link", "address", "route", "rule")

    private val shared by lazy {
        changes(System.getProperty("os.name"), ::startLinuxMonitor).shareIn(
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
            replay = 1,
        )
    }

    fun events(): Flow<Unit> = shared.map { Unit }

    /** Polling remains useful to takeover detection. Recheck traffic only when local interfaces change. */
    fun policyEvents(): Flow<Unit> = policyChanges(shared, ::interfaceFingerprint)

    internal fun policyChanges(changes: Flow<Boolean>, fingerprint: () -> List<String>?): Flow<Unit> = flow {
        var lastFingerprint: List<String>? = null
        var initialized = false
        changes.collect { native ->
            if (native) {
                initialized = true
                emit(Unit)
            } else {
                val current = fingerprint()
                val changed = !initialized || current != lastFingerprint
                initialized = true
                lastFingerprint = current
                if (changed) emit(Unit)
            }
        }
    }

    private fun interfaceFingerprint(): List<String>? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().map { network ->
            val addresses = network.inetAddresses.toList().map { it.hostAddress }.sorted()
            "${network.name}:${network.isUp}:$addresses"
        }.sorted()
    }.getOrNull()

    fun events(
        osName: String,
        launchLinuxMonitor: () -> Process = ::startLinuxMonitor,
    ): Flow<Unit> = changes(osName, launchLinuxMonitor).map { Unit }

    private fun changes(osName: String, launchLinuxMonitor: () -> Process): Flow<Boolean> {
        val changes = when {
            osName.startsWith("Linux", ignoreCase = true) -> linux(launchLinuxMonitor)
            osName.startsWith("Windows", ignoreCase = true) -> windows()
            else -> null
        }
        val polling = flow {
            while (true) {
                emit(false)
                delay(30_000)
            }
        }
        if (changes == null) return polling.buffer(Channel.CONFLATED)
        val delayedPolling = flow {
            delay(30_000)
            emitAll(polling)
        }
        return withSafetyPolling(changes, delayedPolling).buffer(Channel.CONFLATED)
    }

    internal fun withSafetyPolling(native: Flow<Unit>, polling: Flow<Boolean>): Flow<Boolean> {
        val guarded = native.map { true }.catch { failure ->
            if (failure is CancellationException || (failure !is Exception && failure !is LinkageError)) throw failure
            emit(false)
        }
        return merge(guarded, polling)
    }

    private fun startLinuxMonitor(): Process = ProcessBuilder(linuxMonitorCommand)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()

    private fun linux(launch: () -> Process): Flow<Unit> = callbackFlow {
        val process = launch()
        val reader = Thread({
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { trySend(Unit) }
                }
            } catch (_: IOException) {
                // Closing the process also closes its output stream.
            } finally {
                close(IllegalStateException("Network monitor stopped"))
            }
        }, "ozero-network-monitor").apply {
            isDaemon = true
            start()
        }
        trySend(Unit)
        awaitClose {
            process.destroy()
            reader.interrupt()
        }
    }.buffer(Channel.CONFLATED)

    interface IpHelper : StdCallLibrary {
        fun notifyRouteChange2(
            family: Short,
            callback: ChangeCallback,
            context: Pointer?,
            initial: Byte,
            handle: PointerByReference,
        ): Int

        fun notifyIpInterfaceChange(
            family: Short,
            callback: ChangeCallback,
            context: Pointer?,
            initial: Byte,
            handle: PointerByReference,
        ): Int

        fun cancelMibChangeNotify2(handle: Pointer): Int
    }

    interface ChangeCallback : StdCallLibrary.StdCallCallback {
        fun invoke(context: Pointer?, row: Pointer?, notification: Int)
    }

    private fun windows(): Flow<Unit> = callbackFlow {
        val functionMapper = FunctionMapper { _, method ->
            method.name.replaceFirstChar { it.uppercaseChar() }
        }
        val api = Native.load(
            "iphlpapi",
            IpHelper::class.java,
            mapOf(Library.OPTION_FUNCTION_MAPPER to functionMapper),
        )
        val routeHandle = PointerByReference()
        val interfaceHandle = PointerByReference()
        val callback = object : ChangeCallback {
            override fun invoke(context: Pointer?, row: Pointer?, notification: Int) {
                trySend(Unit)
            }
        }
        check(api.notifyRouteChange2(0, callback, null, 0, routeHandle) == 0)
        try {
            check(api.notifyIpInterfaceChange(0, callback, null, 0, interfaceHandle) == 0)
            try {
                trySend(Unit)
                awaitClose { }
            } finally {
                api.cancelMibChangeNotify2(interfaceHandle.value)
            }
        } finally {
            api.cancelMibChangeNotify2(routeHandle.value)
            Reference.reachabilityFence(callback)
        }
    }.buffer(Channel.CONFLATED)
}
