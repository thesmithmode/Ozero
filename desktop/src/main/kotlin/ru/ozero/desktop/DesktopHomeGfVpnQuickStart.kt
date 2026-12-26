package ru.ozero.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.selectGfVpnQuickPacks
import ru.ozero.desktop.settings.startGfVpnPacks

/** Called only after the explicit home consent; cancellation never saves a catalogue result. */
internal suspend fun DesktopAppState.quickStartGfVpnFromHome(
    access: DesktopHomeAccess,
    fetch: suspend (Boolean) -> List<GfVpnCyberportalPack> = { ipv6 ->
        runInterruptible(Dispatchers.IO) { gfVpnController.cyberportalPacks(ipv6).getOrThrow() }
    },
    connect: () -> Unit = {
        homeDismissedFailure = false
        connectDesktopEngine()
    },
) {
    if (!mayBrowseGfVpnFromHome(access)) return
    val reservation = engineSwitch.reserveIdleProbe() ?: run {
        profileError = quickStartBusyError()
        return
    }
    val inputRevision = gfVpnHomeInputRevision.get()
    val navigationRevision = navigationState.revision
    val startGeneration = gfVpnStartGeneration.get()
    val original = gfVpnSettings
    val ipv6 = userPreferences.ipv6Enabled
    var released = false
    gfVpnBusy = true
    gfVpnPublicPacksLoading = true
    gfVpnMessage = "Загрузка каталога Cyberportal…"
    gfVpnError = null
    profileError = null
    try {
        val packs = fetch(ipv6)
        currentCoroutineContext().ensureActive()
        val revisionsMatch = inputRevision == gfVpnHomeInputRevision.get() &&
            navigationRevision == navigationState.revision &&
            startGeneration == gfVpnStartGeneration.get()
        val homeSelected = navigationState.selectedTabState.value == DesktopTab.Home
        val idle = !desktopBackupRestoring && !gfVpnOperationPending && !gfVpnAutoRefreshPending
        val startAllowed = homeModel(access, null).powerAction() == DesktopPowerAction.START
        if (!revisionsMatch || !homeSelected || !idle) return
        if (!startAllowed) return
        if (packs.isEmpty()) {
            profileError = quickStartCatalogueError()
            return
        }
        gfVpnPublicPacks = packs
        // All state checks and the ownership handoff run on the UI thread without suspension.
        gfVpnBusy = false
        gfVpnPublicPacksLoading = false
        reservation.close()
        released = true
        var saved = false
        startGfVpnPacks(
            current = original,
            published = packs,
            chosen = selectGfVpnQuickPacks(packs),
            save = { next ->
                saveGfVpnSettings(next)
                (gfVpnSettings == next && gfVpnError == null).also { saved = it }
            },
            connect = connect,
        )
        if (!saved) profileError = gfVpnError ?: quickStartCatalogueError()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        if (inputRevision == gfVpnHomeInputRevision.get() && navigationRevision == navigationState.revision) {
            profileError = quickStartCatalogueError()
        }
    } finally {
        if (!released) reservation.close()
        gfVpnBusy = false
        gfVpnPublicPacksLoading = false
        if (gfVpnMessage == "Загрузка каталога Cyberportal…") gfVpnMessage = null
    }
}

private fun DesktopAppState.quickStartCatalogueError(): String =
    if (DesktopStrings.resolveTag(userPreferences.languageTag).startsWith("ru", ignoreCase = true)) {
        "Не удалось загрузить каталог Cyberportal. Проверьте сеть и повторите попытку."
    } else {
        "Could not load the Cyberportal catalogue. Check the network and try again."
    }

private fun DesktopAppState.quickStartBusyError(): String =
    if (DesktopStrings.resolveTag(userPreferences.languageTag).startsWith("ru", ignoreCase = true)) {
        "Другая сетевая операция уже выполняется. Дождитесь её завершения и повторите попытку."
    } else {
        "Another network operation is in progress. Wait for it to finish and try again."
    }
