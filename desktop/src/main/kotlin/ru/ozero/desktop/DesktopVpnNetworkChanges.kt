package ru.ozero.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.lang.ref.Reference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

internal object DesktopVpnNetworkChanges {
    fun events(): Flow<Unit> {
        val changes = when {
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> linux()
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> windows()
            else -> null
        }
        val polling = flow {
            while (true) {
                emit(Unit)
                delay(30_000)
            }
        }
        return (changes ?: polling).catch { failure ->
            if (failure is CancellationException || (failure !is Exception && failure !is LinkageError)) throw failure
            emitAll(polling)
        }.buffer(Channel.CONFLATED)
    }

    private fun linux(): Flow<Unit> = callbackFlow {
        val process = ProcessBuilder("ip", "monitor", "link", "route")
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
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
        fun `NotifyRouteChange2`(
            family: Short,
            callback: ChangeCallback,
            context: Pointer?,
            initial: Byte,
            handle: PointerByReference,
        ): Int

        fun `NotifyIpInterfaceChange`(
            family: Short,
            callback: ChangeCallback,
            context: Pointer?,
            initial: Byte,
            handle: PointerByReference,
        ): Int

        fun `CancelMibChangeNotify2`(handle: Pointer): Int
    }

    interface ChangeCallback : StdCallLibrary.StdCallCallback {
        fun invoke(context: Pointer?, row: Pointer?, notification: Int)
    }

    private fun windows(): Flow<Unit> = callbackFlow {
        val api = Native.load("iphlpapi", IpHelper::class.java)
        val routeHandle = PointerByReference()
        val interfaceHandle = PointerByReference()
        val callback = object : ChangeCallback {
            override fun invoke(context: Pointer?, row: Pointer?, notification: Int) {
                trySend(Unit)
            }
        }
        check(api.NotifyRouteChange2(0, callback, null, 0, routeHandle) == 0)
        try {
            check(api.NotifyIpInterfaceChange(0, callback, null, 0, interfaceHandle) == 0)
            try {
                trySend(Unit)
                awaitClose { }
            } finally {
                api.CancelMibChangeNotify2(interfaceHandle.value)
            }
        } finally {
            api.CancelMibChangeNotify2(routeHandle.value)
            Reference.reachabilityFence(callback)
        }
    }.buffer(Channel.CONFLATED)
}
