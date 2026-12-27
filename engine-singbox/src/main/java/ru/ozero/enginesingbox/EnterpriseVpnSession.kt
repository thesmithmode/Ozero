package ru.ozero.enginesingbox

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.EnterpriseVpnConfig
import ru.ozero.singboxfmt.EnterpriseVpnBean
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.UUID
import kotlin.concurrent.thread

/** Owns exactly one CLI child. libbox receives only a loopback SOCKS bridge. */
internal class EnterpriseVpnSession(
    private val bean: EnterpriseVpnBean,
    private val config: EngineConfig.Singbox,
    private val binary: File,
    private val launch: (ProcessBuilder) -> Process = {
        check(binary.isFile && binary.canExecute())
        it.start()
    },
    private val awaitListener: (suspend (Int, String, String) -> Boolean)? = null,
    private val protectServer: () -> EndpointProtection = ::AndroidEndpointProtection,
    private val internalProbe: (String) -> SingboxRoutedProbe = { url ->
        SingboxHttp204RoutedProbe(URL(url), emptyList())
    },
) : ManualProfileSession {
    @Volatile private var child: Process? = null

    @Volatile private var authenticated = false

    private var protection: EndpointProtection? = null

    override suspend fun start(bridgePort: Int): String = withContext(Dispatchers.IO) {
        check(child == null && protection == null)
        val port = ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { it.localPort }
        check(port != bridgePort)
        val user = UUID.randomUUID().toString()
        val password = UUID.randomUUID().toString()
        val bridge = ConfigBuilder.buildEnterpriseSocksBridgeConfig(
            socksPort = port,
            listenPort = bridgePort.takeIf { config.proxyMode },
            probeSocksPort = bridgePort.takeUnless { config.proxyMode },
            ipv6Enabled = config.ipv6Enabled,
            socksUsername = user,
            socksPassword = password,
        )
        if (!config.proxyMode) protection = protectServer()
        val json = EnterpriseVpnConfig.build(
            bean, port, config.ipv6Enabled, socksUsername = user, socksPassword = password,
            protectPath = protection?.path,
        )
        val command = ProcessBuilder(binary.absolutePath, "run", "-c", "stdin")
            .redirectErrorStream(true)
        command.environment().keys.removeAll { key -> key.endsWith("_proxy", ignoreCase = true) }
        val process = launch(command)
        child = process
        drainWithoutLogging(process)
        process.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        val ready = awaitListener?.invoke(port, user, password) ?: withTimeoutOrNull(START_TIMEOUT_MS) {
            while (process.running()) {
                if (authenticatedListener(port, user, password)) return@withTimeoutOrNull true
                delay(RETRY_MS)
            }
            false
        }
        check(ready == true && process.running())
        authenticated = true
        bridge
    }

    override fun isReady(): Boolean = authenticated && child?.running() == true

    override suspend fun probe(bridgePort: Int, routed: SingboxRoutedProbe): RoutedProbeResult {
        val unavailable = RoutedProbeResult.Failure(RoutedProbeResult.Reason.SOCKS_NOT_READY)
        if (!isReady()) return unavailable
        val result = (bean.healthCheckUrl.takeIf(String::isNotEmpty)?.let(internalProbe) ?: routed).probe(bridgePort)
        return if (isReady()) result else unavailable
    }

    override suspend fun stop() = withContext(NonCancellable + Dispatchers.IO) {
        authenticated = false
        try {
            child?.let { process ->
                if (process.running()) {
                    process.destroy()
                    if (!process.awaitExit()) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            process.destroyForcibly()
                        } else {
                            process.destroy()
                        }
                        check(process.awaitExit())
                    }
                }
                child = null
            }
        } finally {
            protection?.close()
            protection = null
        }
        Unit
    }

    private suspend fun Process.awaitExit(): Boolean {
        repeat(15) {
            if (!running()) return true
            delay(25)
        }
        return !running()
    }

    private fun Process.running(): Boolean = try {
        exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun drainWithoutLogging(process: Process) {
        thread(name = "endpoint-output", isDaemon = true) {
            runCatching {
                process.inputStream.use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (input.read(buffer) >= 0) buffer.fill(0)
                }
            }
        }
    }

    private companion object {
        const val START_TIMEOUT_MS = 15_000L
        const val RETRY_MS = 100L
    }
}

private const val LOOPBACK = "127.0.0.1"

private suspend fun authenticatedListener(port: Int, user: String, password: String): Boolean =
    withContext(Dispatchers.IO) {
        runCatching {
            Socket(Proxy.NO_PROXY).use { socket ->
                socket.soTimeout = 400
                socket.connect(InetSocketAddress(LOOPBACK, port), 400)
                authenticateEndpointSocks(socket.getInputStream(), socket.getOutputStream(), user, password)
            }
        }.getOrDefault(false)
    }

internal fun authenticateEndpointSocks(
    input: InputStream,
    output: OutputStream,
    user: String,
    password: String,
): Boolean {
    output.write(byteArrayOf(5, 1, 2))
    output.flush()
    if (input.read() != 5 || input.read() != 2) return false
    val username = user.toByteArray()
    val secret = password.toByteArray()
    output.write(1)
    output.write(username.size)
    output.write(username)
    output.write(secret.size)
    output.write(secret)
    output.flush()
    return input.read() == 1 && input.read() == 0
}
