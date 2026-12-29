package ru.ozero.desktop

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.resolveDesktopWarpProfile
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal fun publishWarpRegistration(
    job: Job,
    cancelled: AtomicBoolean,
    published: AtomicReference<Job?>,
    attemptCancelled: () -> Boolean = { false },
) {
    published.set(job)
    if (cancelled.get() || attemptCancelled()) job.cancel() else job.start()
}

internal suspend fun DesktopAppState.prepareStartupWarp(startup: DesktopVpnStartup): DesktopEngineStartOutcome? {
    if (!warpRuntimeSupport.canConnect) {
        return DesktopEngineStartOutcome.Failed(true, warpRuntimeSupport.connectionUnavailableReason)
    }
    val selected = resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)
    if (selected == null) {
        if (warpRegistrationJob?.isActive == true) {
            return DesktopEngineStartOutcome.Failed(true, "Регистрация WARP уже выполняется.")
        }
        checkRegistrationRoute(startup)?.let { return it }
        registerStartupWarp(startup)?.let { return it }
    }
    val latest = resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)
    if (latest?.id != (selected ?: startup.warpProfile)?.id || !startup.attempt.selection.current()) {
        return DesktopEngineStartOutcome.Cancelled
    }
    startup.warpProfile = latest
    return null
}

private suspend fun DesktopAppState.checkRegistrationRoute(startup: DesktopVpnStartup): DesktopEngineStartOutcome? {
    val attempt = startup.attempt
    if (startup.systemVpn) {
        startup.routesBeforeRegistration = observeStartupRoutes(attempt)
        if (attempt.cancellation.isCancelled) return DesktopEngineStartOutcome.Cancelled
        startup.registrationRequired = attempt.consentHandover || attempt.selection.allowVerifiedKaring
    }
    if (attempt.confirmedOriginalRoute != null &&
        desktopConfirmedHandoverRoute(attempt.confirmedOriginalRoute, startup.routesBeforeRegistration) == null
    ) {
        return handoverRouteChanged(attempt.selection.autoPriority)
    }
    if (attempt.cancellation.isCancelled) return DesktopEngineStartOutcome.Cancelled
    if (startup.systemVpn) attempt.progress.advance(DesktopConnectPhase.PREPARING)
    return null
}

private suspend fun DesktopAppState.registerStartupWarp(startup: DesktopVpnStartup): DesktopEngineStartOutcome? {
    withContext(Dispatchers.Main) { beginWarpRegistration() }
    if (startup.attempt.cancellation.isCancelled) {
        withContext(Dispatchers.Main) { finishWarpRegistration() }
        return DesktopEngineStartOutcome.Cancelled
    }
    try {
        startup.warpProfile = awaitStartupRegistration(startup.attempt)
    } catch (cancelled: CancellationException) {
        if (warpRegistrationJob?.isCancelled == true) {
            return DesktopEngineStartOutcome.Cancelled
        }
        throw cancelled
    } catch (failure: Exception) {
        recordDesktopFailure("WARP", "Profile registration failed", failure)
        return DesktopEngineStartOutcome.Failed(
            true,
            "Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль.",
        )
    } finally {
        withContext(NonCancellable + Dispatchers.Main) {
            finishWarpRegistration()
        }
    }
    return null
}

private suspend fun DesktopAppState.awaitStartupRegistration(
    attempt: DesktopStartAttempt,
): DesktopWarpProfileSlot = supervisorScope {
    val registration = async(start = CoroutineStart.LAZY) {
        warpFirstConnect.resolve(
            selectedProfile = {
                resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)
            },
            saveProfile = { persistRegisteredWarpProfile(it, attempt.selection.current) },
        ) { progress -> updateWarpRegistration(progress) }
    }
    warpRegistrationJob = registration
    publishWarpRegistration(
        registration,
        checkNotNull(attempt.warpCancellation),
        warpFirstConnectRegistration,
        { attempt.cancellation.isCancelled },
    )
    try {
        registration.await()
    } finally {
        warpFirstConnectRegistration.compareAndSet(registration, null)
    }
}
