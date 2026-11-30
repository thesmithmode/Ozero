package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.windows.WindowsAmneziaWarpSessionProvider
import java.util.concurrent.Executors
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
    )

    private enum class Operation { CONNECT, DISCONNECT }

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-warp").apply { isDaemon = false }
    }

    @Volatile
    private var state = State.STOPPED

    @Volatile
    private var operation: Operation? = null

    @Volatile
    private var errorMessage: String? = null

    private var session: AutoCloseable? = null
    @Volatile
    private var activeProfileName: String? = null
    private var closed = false
    private var generation = 0L

    fun snapshot(): Snapshot = Snapshot(state, operation != null, errorMessage, activeProfileName)

    fun connect(profile: DesktopWarpProfile, profileName: String) {
        synchronized(lock) {
            if (closed || operation != null || state != State.STOPPED || session != null) return
            if (currentPlatform() == HostPlatform.WINDOWS) {
                activeProfileName = null
                errorMessage = "Windows WARP is disabled until fail-closed WFP egress protection is integrated."
                state = State.FAILED
                return
            }
            operation = Operation.CONNECT
            state = State.STARTING
            errorMessage = null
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
                            active.onExit.whenComplete { exitCode, failure ->
                                onLinuxSessionExit(sessionGeneration, exitCode, failure)
                            }
                        }
                    }
                } catch (failure: Throwable) {
                    synchronized(lock) {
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

    private enum class HostPlatform { LINUX, WINDOWS, UNSUPPORTED }

    private companion object {
        const val STOP_WAIT_SECONDS = 5L
    }
}
