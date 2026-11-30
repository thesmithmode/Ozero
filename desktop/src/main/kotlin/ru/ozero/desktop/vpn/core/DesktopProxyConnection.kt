package ru.ozero.desktop.vpn.core

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.linux.LinuxHevPrivilegedProvider
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator
import ru.ozero.desktop.vpn.windows.WindowsHevPrivilegedProvider

/**
 * Owns the shared desktop lifecycle for engines that expose a local SOCKS endpoint.
 * The engine stays unconnected until its SOCKS endpoint, HEV packet tunnel, and system
 * route lease have all become ready.
 */
class DesktopProxyConnection(
    private val controller: DesktopVpnController = DesktopVpnController(PlatformRouteConfigurator()),
    private val tunnelConfig: HevSocksTunnelConfig = HevSocksTunnelConfig(),
    private val privilegedProvider: HevPrivilegedProvider = currentPrivilegedProvider(),
) : AutoCloseable {
    private enum class Operation { CONNECT, DISCONNECT }

    data class Snapshot(
        val state: DesktopVpnController.State,
        val operationPending: Boolean,
        val disconnecting: Boolean,
        val engineId: String?,
        val errorMessage: String?,
    )

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-proxy-vpn").apply { isDaemon = false }
    }

    @Volatile
    private var operation: Operation? = null

    @Volatile
    private var activeEngine: DesktopProxyEngine? = null

    @Volatile
    private var errorMessage: String? = null

    private var closed = false

    fun snapshot(): Snapshot {
        val currentState = controller.state
        val cleanupPending = currentState == DesktopVpnController.State.STOPPED &&
            operation != Operation.CONNECT && activeEngine != null
        return Snapshot(
            state = if (cleanupPending) DesktopVpnController.State.FAILED else currentState,
            operationPending = operation != null,
            disconnecting = operation == Operation.DISCONNECT,
            engineId = activeEngine?.id,
            errorMessage = errorMessage ?: when {
                cleanupPending -> CLEANUP_RETRY
                currentState == DesktopVpnController.State.FAILED ->
                    "VPN-движок или системный туннель завершился с ошибкой. Нажмите «Отключить», чтобы очистить сеанс."
                else -> null
            },
        )
    }

    /** Callbacks are asynchronous; [engine] ownership transfers only when this returns `true`. */
    fun connect(engine: DesktopProxyEngine, configJson: String, upstreamHosts: List<String>): Boolean =
        synchronized(lock) {
            if (closed || operation != null || controller.state != DesktopVpnController.State.STOPPED ||
                activeEngine != null
            ) return@synchronized false
            activeEngine = engine
            operation = Operation.CONNECT
            errorMessage = null
            executor.execute {
                try {
                    val routePlan = DesktopRoutePlanFactory.create(tunnelConfig, upstreamHosts)
                    controller.connect(
                        engine = engine,
                        configJson = configJson,
                        tunnelConfig = tunnelConfig,
                        routePlan = routePlan,
                        privilegedProvider = privilegedProvider,
                    )
                } catch (failure: Throwable) {
                    val stopped = runCatching { controller.stop() }
                        .getOrDefault(DesktopVpnController.State.FAILED) == DesktopVpnController.State.STOPPED
                    if (stopped && closeEngineIfIdle()) {
                        errorMessage = safeError(failure)
                    } else {
                        errorMessage = "${safeError(failure)} $CLEANUP_RETRY"
                    }
                } finally {
                    operation = null
                }
            }
            true
        }

    fun disconnect() {
        synchronized(lock) {
            if (closed || operation != null || !hasPendingCleanup()) return
            operation = Operation.DISCONNECT
            errorMessage = null
            executor.execute {
                try {
                    val state = controller.stop()
                    if (state == DesktopVpnController.State.STOPPED) {
                        if (!closeEngineIfIdle()) errorMessage = CLEANUP_RETRY
                    } else {
                        errorMessage = "Не удалось очистить системный туннель. $CLEANUP_RETRY"
                    }
                } catch (_: Throwable) {
                    errorMessage = "Не удалось отключить системный туннель. $CLEANUP_RETRY"
                } finally {
                    operation = null
                }
            }
        }
    }

    /** Blocks only while closing the app and keeps the connection retryable after a failure. */
    fun stopAndClose(): Boolean {
        val task = synchronized(lock) {
            if (closed) return true
            closed = true
            executor.submit<Boolean> {
                operation = Operation.DISCONNECT
                try {
                    if (controller.stop() != DesktopVpnController.State.STOPPED) return@submit false
                    closeEngineIfIdle()
                } catch (_: Throwable) {
                    false
                } finally {
                    operation = null
                }
            }
        }
        val stopped = runCatching { task.get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS) }.getOrDefault(false)
        if (stopped) {
            executor.shutdown()
        } else {
            synchronized(lock) { closed = false }
        }
        return stopped
    }

    override fun close() {
        stopAndClose()
    }

    private fun hasPendingCleanup(): Boolean = controller.state != DesktopVpnController.State.STOPPED ||
        activeEngine != null

    private fun closeEngineIfIdle(): Boolean {
        if (controller.state != DesktopVpnController.State.STOPPED) return false
        val engine = activeEngine ?: return true
        return try {
            if (engine is AutoCloseable) engine.close()
            activeEngine = null
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun safeError(failure: Throwable): String = when (failure) {
        is UnsupportedOperationException -> failure.message ?: "Подключение на этой платформе недоступно."
        is IllegalArgumentException -> failure.message ?: "Параметры VPN-движка недопустимы."
        else -> when {
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
                "Не удалось подключить VPN-движок. Проверьте конфигурацию и права доступа."
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
                "Не удалось подключить VPN-движок. Проверьте конфигурацию и права доступа к TUN."
            else -> "Подключение на этой платформе недоступно."
        }
    }

    companion object {
        private const val CLOSE_TIMEOUT_SECONDS = 20L
        private const val CLEANUP_RETRY = "Нажмите «Отключить», чтобы повторить очистку."

        private fun currentPrivilegedProvider(): HevPrivilegedProvider = when {
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
                LinuxHevPrivilegedProvider()
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
                WindowsHevPrivilegedProvider()
            else -> throw UnsupportedOperationException("The desktop tunnel supports Windows and Linux only.")
        }
    }
}
