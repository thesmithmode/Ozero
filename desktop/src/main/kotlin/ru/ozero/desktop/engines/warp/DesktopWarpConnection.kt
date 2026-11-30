package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.windows.WindowsAmneziaWarpSessionProvider
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Dedicated host runtime boundary: the generic proxy/HEV controller does not own AWG sessions. */
class DesktopWarpConnection : AutoCloseable {
    enum class State {
        STOPPED,
        STARTING,
        ACTIVE_UNVERIFIED,
        STOPPING,
        FAILED,
    }

    data class Snapshot(
        val state: State,
        val operationPending: Boolean,
        val errorMessage: String?,
        val activeProfileName: String?,
        val peerHandshakeConfirmed: Boolean,
        val receivedBytes: Long?,
        val sentBytes: Long?,
    )

    private enum class Operation { CONNECT, DISCONNECT }

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-warp").apply { isDaemon = false }
    }
    private val trafficExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ozero-desktop-warp-stats").apply { isDaemon = true }
    }
    private val trafficSampler = DesktopWarpTrafficSampler()

    @Volatile
    private var state = State.STOPPED

    @Volatile
    private var operation: Operation? = null

    @Volatile
    private var errorMessage: String? = null

    private var session: AutoCloseable? = null
    private var trafficTask: ScheduledFuture<*>? = null
    @Volatile
    private var trafficSample: DesktopWarpTrafficSample? = null
    @Volatile
    private var peerHandshakeConfirmed = false
    @Volatile
    private var activeProfileName: String? = null
    private var closed = false
    private var generation = 0L

    fun snapshot(): Snapshot = Snapshot(
        state = state,
        operationPending = operation != null,
        errorMessage = errorMessage,
        activeProfileName = activeProfileName,
        peerHandshakeConfirmed = peerHandshakeConfirmed,
        receivedBytes = trafficSample?.receivedBytes,
        sentBytes = trafficSample?.sentBytes,
    )

    fun connect(profile: DesktopWarpProfile, profileName: String) {
        synchronized(lock) {
            if (closed || operation != null || state != State.STOPPED || session != null) return
            operation = Operation.CONNECT
            state = State.STARTING
            errorMessage = null
            peerHandshakeConfirmed = false
            activeProfileName = profileName
            val sessionGeneration = ++generation
            executor.execute {
                var linuxProvider: LinuxWarpSessionProvider? = null
                var windowsProvider: WindowsAmneziaWarpSessionProvider? = null
                try {
                    val linux = currentPlatform() == HostPlatform.LINUX
                    val resolved = DesktopWarpRoutePlanFactory.create(profile.config, linux)
                    val runtimeProfile = ru.ozero.enginewarp.WarpIniBuilder.build(resolved.config)
                    val active = when (currentPlatform()) {
                        HostPlatform.LINUX -> LinuxWarpSessionProvider().also {
                            linuxProvider = it
                        }.start(
                            configIni = runtimeProfile,
                            routePlan = resolved.routePlan,
                            dnsServers = resolved.config.dnsServers,
                        )
                        HostPlatform.WINDOWS -> WindowsAmneziaWarpSessionProvider().also {
                            windowsProvider = it
                        }.start(configIni = runtimeProfile, routePlan = resolved.routePlan)
                        HostPlatform.UNSUPPORTED -> throw UnsupportedOperationException(
                            "The AmneziaWG desktop runtime supports Linux and Windows x64 only.",
                        )
                    }
                    synchronized(lock) {
                        session = active
                        state = State.ACTIVE_UNVERIFIED
                        if (active is LinuxWarpSessionProvider.LinuxWarpSession) {
                            peerHandshakeConfirmed = true
                            active.onExit.whenComplete { exitCode, failure ->
                                onLinuxSessionExit(sessionGeneration, exitCode, failure)
                            }
                            startTrafficSampling(resolved.interfaceName)
                        }
                    }
                } catch (failure: Throwable) {
                    synchronized(lock) {
                        peerHandshakeConfirmed = false
                        val pendingCleanup = linuxProvider?.takePendingCleanupSession()
                            ?: windowsProvider?.takePendingCleanupSession()
                        if (pendingCleanup != null) {
                            session = pendingCleanup
                            errorMessage = safeStopError()
                        } else {
                            activeProfileName = null
                            errorMessage = safeError(failure)
                        }
                        state = State.FAILED
                    }
                } finally {
                    operation = null
                }
            }
        }
    }

    fun disconnect() {
        synchronized(lock) {
            if (closed || operation != null || (session == null && state == State.STOPPED)) return
            operation = Operation.DISCONNECT
            state = State.STOPPING
            errorMessage = null
            executor.execute { stopSession() }
        }
    }

    fun stopAndClose(): Boolean {
        val stopTask = synchronized(lock) {
            if (closed) return true
            closed = true
            executor.submit<Boolean> {
                operation = Operation.DISCONNECT
                state = State.STOPPING
                try {
                    val current = session
                    if (current != null) current.close()
                    synchronized(lock) { session = null }
                    clearTrafficSample()
                    peerHandshakeConfirmed = false
                    activeProfileName = null
                    state = State.STOPPED
                    errorMessage = null
                    true
                } catch (_: Throwable) {
                    state = State.FAILED
                    errorMessage = safeStopError()
                    false
                } finally {
                    operation = null
                }
            }
        }
        val stopped = try {
            stopTask.get()
        } catch (_: Exception) {
            false
        }
        if (stopped) {
            executor.shutdown()
            trafficExecutor.shutdownNow()
            runCatching { executor.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS) }
        } else {
            synchronized(lock) { closed = false }
        }
        return stopped
    }

    override fun close() {
        stopAndClose()
    }

    private fun stopSession() {
        try {
            val current = session
            if (current != null) current.close()
            synchronized(lock) { session = null }
            clearTrafficSample()
            peerHandshakeConfirmed = false
            activeProfileName = null
            state = State.STOPPED
            errorMessage = null
        } catch (_: Throwable) {
            state = State.FAILED
            errorMessage = safeStopError()
        } finally {
            operation = null
        }
    }

    private fun onLinuxSessionExit(generationAtStart: Long, exitCode: Int?, failure: Throwable?) {
        synchronized(lock) {
            if (generation != generationAtStart || state != State.ACTIVE_UNVERIFIED) return
            clearTrafficSample()
            peerHandshakeConfirmed = false
            state = State.FAILED
            errorMessage = if (failure == null && exitCode == 0) {
                "The Linux WARP helper stopped unexpectedly. Routes remain fail-closed until Disconnect succeeds."
            } else {
                "The Linux WARP runtime exited unexpectedly. Routes remain fail-closed until Disconnect succeeds."
            }
        }
    }

    private fun currentPlatform(): HostPlatform {
        val osName = System.getProperty("os.name").orEmpty()
        val architecture = System.getProperty("os.arch").lowercase()
        if (architecture !in setOf("amd64", "x86_64", "x64")) return HostPlatform.UNSUPPORTED
        return when {
            osName.startsWith("Linux", ignoreCase = true) -> HostPlatform.LINUX
            osName.startsWith("Windows", ignoreCase = true) -> HostPlatform.WINDOWS
            else -> HostPlatform.UNSUPPORTED
        }
    }

    private fun safeError(): String = when (currentPlatform()) {
        HostPlatform.LINUX ->
            "Подключение WARP не удалось. Проверьте установку helper/runtime, права pkexec и поддержку systemd-resolved."
        HostPlatform.WINDOWS ->
            "Подключение WARP не удалось. Запустите Ozero от имени администратора и проверьте профиль."
        HostPlatform.UNSUPPORTED -> "WARP доступен только на Linux x64 и Windows x64."
    }

    private fun safeError(failure: Throwable): String = when {
        currentPlatform() == HostPlatform.LINUX &&
            failure.message?.contains("peer did not complete a handshake", ignoreCase = true) == true ->
            "WARP peer не ответил на handshake за отведённое время. Проверьте профиль и сетевую доступность endpoint."
        else -> safeError()
    }

    private fun safeStopError(): String = when (currentPlatform()) {
        HostPlatform.LINUX -> "Не удалось полностью очистить WARP tunnel/route lease. Нажмите «Отключить» повторно."
        HostPlatform.WINDOWS -> "Не удалось удалить WARP Windows service/runtime. Нажмите «Отключить» повторно."
        HostPlatform.UNSUPPORTED -> "Не удалось завершить очистку WARP runtime. Повторите отключение."
    }

    private fun startTrafficSampling(interfaceName: String) {
        synchronized(lock) {
            trafficTask?.cancel(true)
            trafficSample = null
            trafficTask = trafficExecutor.scheduleAtFixedRate(
                {
                    trafficSampler.sample(interfaceName)?.let { trafficSample = it }
                },
                0,
                TRAFFIC_SAMPLE_INTERVAL_SECONDS,
                TimeUnit.SECONDS,
            )
        }
    }

    private fun clearTrafficSample() {
        synchronized(lock) {
            trafficTask?.cancel(true)
            trafficTask = null
            trafficSample = null
        }
    }

    private enum class HostPlatform { LINUX, WINDOWS, UNSUPPORTED }

    private companion object {
        const val STOP_WAIT_SECONDS = 5L
        const val TRAFFIC_SAMPLE_INTERVAL_SECONDS = 1L
    }
}
