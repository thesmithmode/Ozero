package ru.ozero.enginefptn

import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.VpnSocketProtectorHolder
import java.io.InputStream

/** Owns the native client and TUN streams. Mutations are serialized by FptnEngine. */
internal class FptnTunTransport(
    private val wsClient: FptnWebSocketClient,
    private val tunIo: FptnTunIo,
    private val stats: MutableStateFlow<EngineStats>,
    private val onEngineFailed: (String) -> Unit,
) {
    private var tunScope: CoroutineScope? = null

    @Volatile
    private var _nativeHandle: Long = 0L

    private var _pfd: ParcelFileDescriptor? = null

    // Chain shutdown deliberately releases its registration after a failed or
    // timed-out stop. A later start may retry only known unfinished cleanup,
    // never tear down a still-active transport.
    var cleanupPending: Boolean = false
        private set

    suspend fun attach(
        tunFd: Int,
        server: FptnServer,
        serverIp: String,
        token: String,
        bypassMethod: String,
        sniDomain: String,
    ): TunAttachResult {
        if (hasOwnedTransport) {
            try {
                stop()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                PersistentLoggers.error(TAG, "Previous FPTN transport cleanup failed: ${failure.javaClass.simpleName}")
                return TunAttachResult.Failure("Previous FPTN transport cleanup failed")
            }
        }

        Log.d(TAG, "attachTun: opening TUN")

        val tun = try {
            tunIo.open(tunFd)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            PersistentLoggers.error(TAG, "Could not open FPTN TUN: ${failure.javaClass.simpleName}")
            return TunAttachResult.Failure("Could not open FPTN TUN")
        }
        configureCallbacks(tun)

        Log.d(TAG, "attachTun: creating native handle method=$bypassMethod")
        val handle = runCatching {
            wsClient.nativeCreate(
                serverIp = serverIp,
                serverPort = server.port,
                tunIpv4 = "10.10.0.1",
                tunIpv6 = "fd00::1",
                sni = sniDomain,
                accessToken = token,
                md5Fingerprint = server.md5Fingerprint,
                censorshipStrategy = bypassMethod,
            ).also { check(it != 0L) { "Native FPTN handle is empty" } }
        }.getOrElse { e ->
            tun.close()
            tun.abortAttach()
            _pfd = null
            PersistentLoggers.error(TAG, "nativeCreate failed: ${e.message}")
            return TunAttachResult.Failure("nativeCreate failed: ${e.message}")
        }
        // Retain the native owner even if starting it or transferring the TUN fails.
        _nativeHandle = handle
        Log.d(TAG, "attachTun: handle=$handle, starting WS thread")
        runCatching {
            check(wsClient.nativeRun(handle)) { "WebSocket refused to start" }
        }.getOrElse { e ->
            abortFailedAttach(tun, handle)
            PersistentLoggers.error(TAG, "nativeRun failed: ${e.message}")
            return TunAttachResult.Failure("nativeRun failed: ${e.message}")
        }
        runCatching { tun.completeAttach() }.getOrElse { e ->
            abortFailedAttach(tun, handle)
            PersistentLoggers.error(TAG, "attachTun ownership transfer failed: ${e.message}")
            return TunAttachResult.Failure("attachTun ownership transfer failed: ${e.message}")
        }
        _pfd = tun.pfd

        launchTunReader(tun, handle)

        Log.d(TAG, "attachTun: TUN read loop launched")
        return TunAttachResult.Success
    }

    private fun configureCallbacks(tun: FptnTunStreams) {
        val fos = tun.output

        wsClient.onOpen = {
            Log.d(TAG, "WS connected")
            stats.value = stats.value.copy(activeConnections = 1, connectedSince = System.currentTimeMillis())
        }
        wsClient.onMessage = { bytes ->
            try {
                fos.write(bytes)
            } catch (_: Exception) {
            }
        }
        wsClient.onFailure = {
            PersistentLoggers.error(TAG, "WS failure: all reconnect attempts exhausted")
            stats.value = stats.value.copy(activeConnections = 0, connectedSince = 0L)
            onEngineFailed("fptn-ws-reconnect-exhausted")
        }
        wsClient.onSocketOpened = { socketFd ->
            if (VpnSocketProtectorHolder.protectIfBound(socketFd) == false) {
                PersistentLoggers.error(TAG, "WS socket protection failed")
                onEngineFailed("fptn-ws-socket-protection-failed")
            }
        }
    }

    private fun launchTunReader(tun: FptnTunStreams, handle: Long) {
        tunScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        tunScope = scope

        scope.launch { readTunPackets(tun, handle) }
    }

    private fun CoroutineScope.readTunPackets(tun: FptnTunStreams, handle: Long) {
        tun.input.use { fis ->
            val buf = ByteArray(65535)
            try {
                forwardTunPackets(fis, buf, handle)
            } catch (e: Exception) {
                if (isActive && _nativeHandle == handle) {
                    PersistentLoggers.error(TAG, "TUN read loop terminated: ${e.javaClass.simpleName}")
                } else {
                    Log.d(TAG, "TUN read loop stopped: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun CoroutineScope.forwardTunPackets(input: InputStream, buffer: ByteArray, handle: Long) {
        while (isActive) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n > 0 && isActive && _nativeHandle == handle) {
                wsClient.nativeSend(handle, buffer.copyOf(n), n.toLong())
            }
        }
    }

    suspend fun awaitReady(): EnginePlugin.ReadyResult {
        val handle = _nativeHandle
        if (handle == 0L) {
            PersistentLoggers.error(TAG, "awaitReady: no native handle")
            return EnginePlugin.ReadyResult.Timeout("No WS handle")
        }

        Log.d(TAG, "awaitReady: polling WS started (timeout=${READY_TIMEOUT_MS}ms)")
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (wsClient.nativeIsStarted(handle)) {
                Log.d(TAG, "awaitReady: WS ready")
                return EnginePlugin.ReadyResult.Ready
            }
            delay(READY_POLL_MS)
        }
        PersistentLoggers.error(TAG, "awaitReady: timeout after ${READY_TIMEOUT_MS}ms - WS never started")
        return EnginePlugin.ReadyResult.Timeout("FPTN WebSocket not started within ${READY_TIMEOUT_MS}ms")
    }

    val hasOwnedTransport: Boolean
        get() =
            _nativeHandle != 0L || _pfd != null || tunScope != null

    private fun destroyNativeHandle(handle: Long) {
        if (handle == 0L) return
        // Destroy may throw. Keep the handle until the native side confirms release.
        wsClient.nativeDestroy(handle)
        if (_nativeHandle == handle) _nativeHandle = 0L
    }

    private fun abortFailedAttach(tun: FptnTunStreams, handle: Long) {
        tun.close()
        try {
            tun.abortAttach()
        } finally {
            runCatching { destroyNativeHandle(handle) }.onFailure {
                cleanupPending = true
                PersistentLoggers.error(TAG, "FPTN native owner retained after failed attach")
            }
        }
    }

    suspend fun stop() {
        cleanupPending = true
        val scope = tunScope
        val handle = _nativeHandle
        var failure: Throwable? = null
        fun rememberFailure(error: Throwable) {
            val earlier = failure
            if (earlier == null) {
                failure = error
            } else if (earlier !== error) {
                earlier.addSuppressed(error)
            }
        }
        try {
            if (handle != 0L) wsClient.nativeStop(handle)
        } catch (error: Throwable) {
            rememberFailure(error)
        }
        var tunCloseFailed = false
        try {
            _pfd?.close()
            _pfd = null
        } catch (error: Throwable) {
            tunCloseFailed = true
            rememberFailure(error)
        }
        if (tunCloseFailed && scope != null && scope.coroutineContext[Job]?.isCompleted == false) {
            // Cancelling a coroutine does not interrupt a blocking TUN read. If the
            // descriptor did not close, retain both owners and let a later stop retry.
            scope.cancel()
            cleanupPending = hasOwnedTransport
            throw checkNotNull(failure)
        }
        try {
            scope?.cancel()
            scope?.coroutineContext?.get(Job)?.join()
        } catch (error: Throwable) {
            rememberFailure(error)
        } finally {
            tunScope = null
            try {
                withContext(NonCancellable) {
                    try {
                        destroyNativeHandle(handle)
                    } catch (error: Throwable) {
                        rememberFailure(error)
                    }
                }
            } finally {
                cleanupPending = hasOwnedTransport
            }
        }
        failure?.let { throw it }
    }

    private companion object {
        const val TAG = "FptnEngine"
        const val READY_TIMEOUT_MS = 30_000L
        const val READY_POLL_MS = 300L
    }
}
