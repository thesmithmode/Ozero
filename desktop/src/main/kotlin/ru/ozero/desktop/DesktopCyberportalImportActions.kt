package ru.ozero.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.settings.DesktopCyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack

internal fun DesktopAppState.importCyberportalCatalog(
    isCurrent: () -> Boolean,
    completed: () -> Unit,
    fetch: suspend () -> List<CyberportalPack> = {
        withContext(Dispatchers.IO) {
            DesktopCyberportalCatalog().fetch()
        }
    },
) {
    if (!canEditSubscriptionCatalog()) return
    addSubscriptionError = null
    val existingAtStart = subscriptionGroups.map { it.url }
    coroutineScope.launch {
        val result = runCatching { fetch() }
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return@launch
        result.onSuccess { packs ->
            if (!canEditSubscriptionCatalog()) {
                addSubscriptionErrorMessage.setResource("singbox_manual_links_error_storage")
                return@onSuccess
            }
            val current = subscriptionGroups
            val groups = DesktopCyberportalCatalog().merge(current, packs, existingAtStart)
            runCatching { if (groups != current) subscriptionStore.save(groups) }
                .onSuccess {
                    subscriptionGroups = groups
                    completed()
                }
                .onFailure { addSubscriptionErrorMessage.setResource("singbox_manual_links_error_storage") }
        }.onFailure { addSubscriptionErrorMessage.setResource("singbox_refresh_error_network") }
    }
}
