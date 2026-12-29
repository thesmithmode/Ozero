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
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn

internal object DesktopVpnNetworkChanges {
    internal val linuxMonitorCommand = listOf(
        DesktopVpnRoutes.linuxIpExecutable(), "monitor", "link", "address", "route", "rule",
    )

    private val shared by lazy {
        changes(System.getProperty("os.name"), ::startLinuxMonitor).shareIn(
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
            replay = 1,
        )
    }

    fun events(): Flow<Unit> = shared.map { Unit }

    enum class PolicyEvent { NETWORK_CHANGED, EVIDENCE_EXPIRED }

    /** Route changes invalidate immediately; polling also expires evidence that native monitors cannot observe. */
    fun policyEvents(): Flow<PolicyEvent> =
        policyChanges(shared, fingerprint = ::interfaceFingerprint).flowOn(Dispatchers.IO)

    internal fun policyChanges(
        changes: Flow<Boolean>,
        nowNanos: () -> Long = System::nanoTime,
        fingerprint: () -> List<String>?,
    ): Flow<PolicyEvent> = flow {
        var lastFingerprint: List<String>? = null
        var lastCheck: Long? = null
        changes.collect { native ->
            // A route-only native event still matters. Take its snapshot as the baseline for the next poll.
            val current = fingerprint()
            val now = nowNanos()
            val previous = lastCheck
            val expired = previous == null || now - previous >= MAX_POLICY_EVIDENCE_AGE_NANOS
            val changed = native || current != lastFingerprint
            lastFingerprint = current
            if (changed || expired) {
                lastCheck = now
                val invalidate = changed || current.isNullOrEmpty()
                emit(if (invalidate) PolicyEvent.NETWORK_CHANGED else PolicyEvent.EVIDENCE_EXPIRED)
            }
        }
    }

    // Linux route netlink and Windows IP Helper need not signal resolver-only changes.
    // Reuse the existing safety poll rather than opening a second native subscription or timer.
    private const val MAX_POLICY_EVIDENCE_AGE_NANOS = 600_000_000_000L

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
        return withSafetyPolling(changes, delayedPolling)
    }

    private enum class MonitorEvent { NATIVE, POLL, LOST }

    internal fun withSafetyPolling(
        native: Flow<Unit>,
        polling: Flow<Boolean>,
        nowNanos: () -> Long = System::nanoTime,
    ): Flow<Boolean> {
        val guarded = native.map { MonitorEvent.NATIVE }.retryWhen { failure, attempt ->
            if (failure is CancellationException || failure !is Exception) return@retryWhen false
            emit(MonitorEvent.LOST)
            val backoff = 5_000L shl attempt.coerceAtMost(5L).toInt()
            delay(backoff.coerceAtMost(120_000L))
            true
        }.catch { failure ->
            if (failure !is LinkageError) throw failure
            emit(MonitorEvent.LOST)
        }
        val pulses = polling.map { if (it) MonitorEvent.NATIVE else MonitorEvent.POLL }
        return flow {
            var unavailable = false
            var lastInvalidation = 0L
            // Serialize observer availability and polling; a poll cannot overwrite a pending native change.
            merge(guarded, pulses).buffer(0).collect { event ->
                val now = nowNanos()
                val invalidate = when (event) {
                    MonitorEvent.NATIVE -> {
                        unavailable = false
                        true
                    }
                    MonitorEvent.LOST -> {
                        val firstLoss = !unavailable
                        unavailable = true
                        firstLoss || now - lastInvalidation >= DEGRADED_RECHECK_NANOS
                    }
                    MonitorEvent.POLL -> unavailable && now - lastInvalidation >= DEGRADED_RECHECK_NANOS
                }
                if (invalidate) lastInvalidation = now
                emit(invalidate)
            }
        }
    }

    // An unchanged interface address is not proof that routes and DNS still match.
    // Only while native monitoring is unavailable, expire successful evidence at most once per two minutes.
    private const val DEGRADED_RECHECK_NANOS = 120_000_000_000L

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
