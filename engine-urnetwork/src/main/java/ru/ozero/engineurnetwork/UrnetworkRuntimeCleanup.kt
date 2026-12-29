package ru.ozero.engineurnetwork

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean

internal class UrnetworkRuntimeCleanup(private val cleanupUncertain: AtomicBoolean) {
    suspend fun release() {
        val outcome = runCatching {
            withContext(Dispatchers.Main.immediate) {
                withTimeoutOrNull(RUNTIME_RELEASE_TIMEOUT_MS) { UrnetworkRuntime.release() }
            }
        }
        val state = when {
            outcome.isFailure -> {
                PersistentLoggers.warn(
                    TAG,
                    "runtime release threw: ${outcome.exceptionOrNull()?.message} - " +
                        "Go runtime may hold UDP/file handles, URnetwork app may crash",
                )
                ReleaseState.UNCONFIRMED
            }
            outcome.getOrNull() == null -> {
                PersistentLoggers.warn(
                    TAG,
                    "runtime release timed out after ${RUNTIME_RELEASE_TIMEOUT_MS}ms - " +
                        "Sdk.freeMemory hung, Go-runtime resources may leak",
                )
                ReleaseState.UNCONFIRMED
            }
            outcome.getOrNull() == false -> ReleaseState.UNCONFIRMED
            else -> ReleaseState.RELEASED
        }
        if (state == ReleaseState.RELEASED) {
            Log.i(TAG, "stop complete - runtime released")
        } else {
            cleanupUncertain.set(true)
            PersistentLoggers.warn(TAG, "stop complete - runtime release not confirmed")
        }
    }

    private enum class ReleaseState { RELEASED, UNCONFIRMED }

    private companion object {
        const val TAG = "RealUrnetworkSdkBridge"
        const val RUNTIME_RELEASE_TIMEOUT_MS = 2_000L
    }
}
