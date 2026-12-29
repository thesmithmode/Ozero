package ru.ozero.desktop

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.settings.DesktopLogStore

internal class DesktopIpMetadataLookup(val job: Job, val engineId: String)

internal fun publishDesktopIpLookup(
    lookup: DesktopIpMetadataLookup,
    published: AtomicReference<DesktopIpMetadataLookup?>,
    isCurrent: () -> Boolean,
    onPublished: () -> Unit = {},
): Boolean {
    if (!isCurrent() || !published.compareAndSet(null, lookup)) {
        lookup.job.cancel()
        return false
    }
    lookup.job.invokeOnCompletion { published.compareAndSet(lookup, null) }
    if (!isCurrent() || published.get() !== lookup) {
        published.compareAndSet(lookup, null)
        lookup.job.cancel()
        return false
    }
    onPublished()
    if (!isCurrent() || published.get() !== lookup) {
        published.compareAndSet(lookup, null)
        lookup.job.cancel()
        return false
    }
    val started = lookup.job.start()
    if (!started) published.compareAndSet(lookup, null)
    return started
}

internal fun DesktopAppState.requestStartupIp(
    engineId: String,
    cancellation: DesktopEngineSwitch.Cancellation,
    metadataRequestGeneration: Long,
) {
    lateinit var lookup: DesktopIpMetadataLookup
    val lookupJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
        try {
            val metadata = desktopIpInfoProvider.fetch().getOrNull()
            withContext(Dispatchers.IO) {
                runCatching {
                    desktopLogStore.append(
                        if (metadata == null) {
                            DesktopLogStore.Level.WARN
                        } else {
                            DesktopLogStore.Level.INFO
                        },
                        "Connection",
                        if (metadata == null) {
                            "Connection IP metadata unavailable"
                        } else {
                            "Connection IP metadata retrieved"
                        },
                    )
                }
            }
            withContext(Dispatchers.Main) {
                if (desktopIpMetadataRequestGeneration.get() == metadataRequestGeneration) {
                    desktopConnectionIpMetadata =
                        DesktopConnectionIpMetadata(engineId, metadata)
                }
            }
        } finally {
            // A reconnect may already have a new lookup for the same engine.
            desktopIpMetadataLookup.compareAndSet(lookup, null)
        }
    }
    lookup = DesktopIpMetadataLookup(lookupJob, engineId)
    publishDesktopIpLookup(
        lookup,
        desktopIpMetadataLookup,
        isCurrent = {
            !cancellation.isCancelled &&
                desktopIpMetadataRequestGeneration.get() == metadataRequestGeneration
        },
    )
}
