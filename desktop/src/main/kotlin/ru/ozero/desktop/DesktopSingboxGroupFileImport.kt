package ru.ozero.desktop

import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import ru.ozero.desktop.settings.AUTO_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.DesktopSingboxShareImportException
import ru.ozero.desktop.settings.DesktopSingboxShareLinkImporter
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.prepareDesktopManualSingboxGroup

private data class GroupFile(val text: String, val group: DesktopSubscriptionGroup)
private class GroupFileReadException(cause: Exception) : Exception(cause)

internal fun readDesktopSingboxGroupFile(file: File): ByteArray = file.inputStream().use {
    it.readNBytes(DesktopSingboxShareLinkImporter.MAX_MANUAL_INPUT_BYTES + 1)
}

private fun readGroupFileBytes(file: File, read: (File) -> ByteArray): ByteArray = try {
    read(file)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    throw GroupFileReadException(failure)
}

private fun decodeGroupFile(bytes: ByteArray): String {
    if (bytes.size > DesktopSingboxShareLinkImporter.MAX_MANUAL_INPUT_BYTES) {
        throw DesktopSingboxShareImportException("too_large", "")
    }
    return try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (failure: java.nio.charset.CharacterCodingException) {
        throw GroupFileReadException(failure)
    }
}

internal fun DesktopAppState.cancelDesktopManualGroupImport(): Boolean {
    if (singboxManualImportInProgress && subscriptionCatalogCommitting) return false
    if (singboxManualImportInProgress) singboxProfileImportJob?.cancel()
    return true
}

internal fun DesktopAppState.onSingboxManualDialogChanged(open: Boolean) {
    if (open && !singboxManualDialogOpen) singboxManualDialogGeneration++
    singboxManualDialogOpen = open
}

internal fun DesktopAppState.startDesktopSingboxGroupFileImport(file: File, read: (File) -> ByteArray) {
    if (!subscriptionStoreAvailable) {
        subscriptionErrorMessage.setResource("singbox_manual_links_error_storage")
        return
    }
    val name = file.nameWithoutExtension
    val dialogGeneration = singboxManualDialogGeneration
    var text = ""
    singboxManualFileImport = null
    startDesktopGroupImport(name, manual = false, load = { groups ->
        text = decodeGroupFile(readGroupFileBytes(file, read))
        GroupFile(text, prepareDesktopManualSingboxGroup(groups, name, text))
    }, failed = { failure ->
        if ((failure as? DesktopSingboxShareImportException)?.errorCode == "too_large") {
            subscriptionErrorMessage.setResource("singbox_file_import_too_large")
        } else if (failure is GroupFileReadException) {
            subscriptionErrorMessage.setResource("singbox_file_import_failed")
        } else if (singboxManualDialogOpen || singboxManualDialogGeneration != dialogGeneration) {
            subscriptionErrorMessage.setResource(manualSingboxImportErrorKey(failure))
        } else {
            singboxManualFileImportErrorKey = manualSingboxImportErrorKey(failure)
            singboxManualFileImport = name to text
        }
    })
}

internal fun DesktopAppState.startDesktopManualGroupImport(
    name: String,
    links: String,
    prepare: (List<DesktopSubscriptionGroup>, String, String) -> DesktopSubscriptionGroup =
        ::prepareDesktopManualSingboxGroup,
    save: (List<DesktopSubscriptionGroup>) -> Unit = subscriptionStore::save,
) {
    singboxManualImportSuccess = null
    startDesktopGroupImport(
        name, manual = true,
        load = { groups -> GroupFile(links, prepare(groups, name, links)) },
        failed = { manualImportErrorKey = manualSingboxImportErrorKey(it) }, save = save,
    )
}

private fun DesktopAppState.startDesktopGroupImport(
    name: String,
    manual: Boolean,
    load: (List<DesktopSubscriptionGroup>) -> GroupFile,
    failed: (Throwable) -> Unit,
    save: (List<DesktopSubscriptionGroup>) -> Unit = subscriptionStore::save,
) {
    if (singboxProfileImportJob?.isActive == true || !canEditSubscriptionCatalog() || singboxProfileChangeBlocked()) {
        if (manual) failed(IllegalStateException("Subscription import is unavailable"))
        return
    }
    val originalProfile = profile
    val originalSelection = userPreferences.singboxSelectionId
    val originalEngine = userPreferences.lastEngineId
    val originalGroups = subscriptionGroups
    if (manual) {
        singboxManualImportInProgress = true
    } else {
        singboxGroupFileImportInProgress = true
    }
    singboxProfileImportJob = coroutineScope.launch(Dispatchers.Main, start = CoroutineStart.UNDISPATCHED) {
        try {
            val result = try {
                Result.success(runInterruptible(Dispatchers.IO) { load(originalGroups) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            val imported = result.getOrElse {
                failed(it)
                return@launch
            }
            if (!desktopGroupImportIsCurrent(originalProfile, originalSelection, originalEngine, originalGroups)) {
                failed(IllegalStateException("Subscription state changed during import"))
                return@launch
            }
            val groups = originalGroups + imported.group
            refreshingSubscriptionId = AUTO_SUBSCRIPTIONS_REFRESH_ID
            subscriptionCatalogCommitting = true
            try {
                withContext(NonCancellable) {
                    val saved = withContext(Dispatchers.IO) { runCatching { save(groups) } }
                    saved.onSuccess {
                        subscriptionGroups = groups
                        manualImportErrorKey = null
                        if (manual) singboxManualImportSuccess = name to imported.text
                    }.onFailure(failed)
                }
            } finally {
                subscriptionCatalogCommitting = false
                refreshingSubscriptionId = null
            }
        } finally {
            if (manual) {
                singboxManualImportInProgress = false
            } else {
                singboxGroupFileImportInProgress = false
            }
        }
    }
}

private fun DesktopAppState.desktopGroupImportIsCurrent(
    originalProfile: ru.ozero.desktop.engines.singbox.SingboxDesktopProfile?,
    originalSelection: String?,
    originalEngine: String?,
    originalGroups: List<DesktopSubscriptionGroup>,
): Boolean = profile === originalProfile &&
    userPreferences.singboxSelectionId == originalSelection &&
    userPreferences.lastEngineId == originalEngine &&
    !singboxProfileChangeBlocked() &&
    canEditSubscriptionCatalog() &&
    subscriptionGroups == originalGroups

internal val DesktopAppState.importManualSingboxLinks: (String, String) -> Boolean get() = import@{ name, links ->
    startDesktopManualGroupImport(name, links)
    false
}

internal fun manualSingboxImportErrorKey(failure: Throwable): String {
    val code = when ((failure as? DesktopSingboxShareImportException)?.errorCode) {
        "empty" -> "empty"
        "unsupported", "insecure_tls" -> "unsupported"
        "invalid", "too_large", "too_many" -> "parse"
        else -> "storage"
    }
    return "singbox_manual_links_error_$code"
}
