package ru.ozero.enginesingbox

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.ozero.enginescore.LogSanitizer
import ru.ozero.enginescore.PersistentLoggers
import java.io.File

internal fun logSingboxProcessExitInfo(context: Context, engineScope: CoroutineScope, processId: Int) {
    if (processId <= 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    engineScope.launch {
        val activityManager = context.getSystemService(ActivityManager::class.java) ?: return@launch
        var exit: android.app.ApplicationExitInfo? = null
        for (attempt in 0 until EXIT_INFO_ATTEMPTS) {
            exit = runCatching {
                activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 64)
                    .firstOrNull { it.pid == processId }
            }.getOrNull()
            if (exit != null) break
            if (attempt < EXIT_INFO_ATTEMPTS - 1) delay(EXIT_INFO_RETRY_MS)
        }
        val checkpoints = SingboxRuntimeCheckpointStore.read(File(context.filesDir, "singbox"), processId)
            .map(::sanitizeExitDetail)
        val resolvedExit = exit
        if (resolvedExit == null) {
            PersistentLoggers.warn(
                TAG,
                "engine process exit pid=$processId reason=unavailable checkpoints=${checkpoints.joinToString(" || ")}",
            )
            return@launch
        }
        val trace = runCatching {
            resolvedExit.traceInputStream?.bufferedReader()?.use { it.readText().take(2_000) }.orEmpty()
        }.getOrDefault("")
        PersistentLoggers.warn(
            TAG,
            "engine process exit pid=$processId reason=${resolvedExit.reason} status=${resolvedExit.status} " +
                "importance=${resolvedExit.importance} pss=${resolvedExit.pss} rss=${resolvedExit.rss} " +
                "timestamp=${resolvedExit.timestamp} " +
                "description=${sanitizeExitDetail(resolvedExit.description.orEmpty())} " +
                "trace=${sanitizeExitDetail(trace)} checkpoints=${checkpoints.joinToString(" || ")}",
        )
    }
}

private fun sanitizeExitDetail(value: String): String =
    LogSanitizer.sanitize(value).replace(EXIT_LOCATION_TOKEN, "<redacted-location>")

private val EXIT_LOCATION_TOKEN = Regex("""\S*[./\\:]\S*""")
private const val TAG = "SingboxEngine"
private const val EXIT_INFO_ATTEMPTS = 8
private const val EXIT_INFO_RETRY_MS = 250L
