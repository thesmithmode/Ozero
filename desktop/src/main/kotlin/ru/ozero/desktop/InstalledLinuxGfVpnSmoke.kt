package ru.ozero.desktop

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.tgwss.WarpSocksSocketFactory
import ru.ozero.desktop.vpn.core.ProxyEngineSession

/**
 * Installed gfVPN v2 VLESS/TCP smoke. The peer and destination listen only on loopback.
 * Production startup still performs its normal external readiness probe.
 */
internal object InstalledLinuxGfVpnSmoke {
    private const val HOST = "127.0.0.1"
    private const val TIMEOUT_MS = 5_000
    private const val RESOURCE = "/native/gfvpn/linux-x86_64/xray"
    private const val SUCCESS = "OZERO_INSTALLED_GFVPN_VLESS_OK"

    private class Progress(var stage: String = "preflight")

    fun run(): Boolean {
        val progress = Progress()
        return try {
            check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
            val workspace = Files.createTempDirectory(
                "ozero-gfvpn-smoke-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
            try {
                progress.stage = "peer-setup"
                MarkerEndpoint().use { endpoint ->
                    val peer = Peer(workspace, endpoint.port)
                    val runtime = GfVpnV2Runtime.bundled().createEngine()
                    val ports = RealPorts(
                        peer,
                        endpoint,
                        object : RuntimePort {
                            override fun start(config: String) = runtime.start(config)
                            override fun close() = runtime.close()
                        },
                        markerPort = endpoint.port,
                    )
                    InstalledLinuxGfVpnScenario(ports) { progress.stage = it }.runScenarios()
                }
            } finally {
                Files.walk(workspace).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
            println(SUCCESS)
            true
        } catch (_: Throwable) {
            println("OZERO_INSTALLED_GFVPN_FAILED stage=${progress.stage}")
            false
        }
    }

    internal interface PeerPort {
        val id: String
        val port: Int
        fun start()
        fun stop()
    }

    internal interface EndpointPort {
        val marker: String
        fun hitCount(): Int
    }

    internal interface RuntimePort {
        fun start(config: String): ProxyEngineSession
        fun close()
    }

    internal class RealPorts(
        private val peer: PeerPort,
        private val endpoint: EndpointPort,
        private val runtime: RuntimePort,
        private val markerPort: Int,
        private val isListening: (Int) -> Boolean = InstalledLinuxGfVpnSmoke::canConnect,
        private val request: (ProxyEngineSession, Int) -> String = InstalledLinuxGfVpnSmoke::requestMarker,
    ) : InstalledLinuxGfVpnPorts {
        private var session: ProxyEngineSession? = null
        override val marker: String get() = endpoint.marker

        override fun startPeer() = peer.start()
        override fun stopPeer() = peer.stop()
        override fun hits(): Int = endpoint.hitCount()

        override fun startEngine() {
            check(session == null)
            val link = "vless://${peer.id}@$HOST:${peer.port}?type=tcp&security=none"
            val config = JSONObject()
                .put("links", JSONArray().put(link))
                .put("selection", "auto")
                .toString()
            session = runtime.start(config)
        }

        override fun stopEngine() {
            val active = checkNotNull(session)
            active.close()
            check(active.onExit?.toCompletableFuture()?.get(5, TimeUnit.SECONDS) != null)
            check(!isListening(active.port))
            session = null
        }

        override fun request(): String = request(checkNotNull(session), markerPort)

        override fun close() {
            withSmokeCleanup(peer::stop) {
                runtime.close()
            }
        }
    }

    private fun canConnect(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(HOST, port), 500) }
        true
    } catch (_: java.io.IOException) {
        false
    }

    internal fun requestMarker(session: ProxyEngineSession, port: Int): String {
        val credentials = checkNotNull(session.socksCredentials)
        check(session.host == HOST)
        val client = OkHttpClient.Builder()
            .socketFactory(WarpSocksSocketFactory(session.port, credentials.username, credentials.password))
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = markerAddress(hostname)
            })
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .build()
        val request = Request.Builder().url("http://$HOST:$port/marker").build()
        try {
            return client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw java.net.ProtocolException("Marker response rejected")
                val body = checkNotNull(response.body)
                readMarkerBody(body.source())
            }
        } finally {
            client.connectionPool.evictAll()
        }
    }

    internal fun readMarkerBody(source: okio.BufferedSource): String {
        return try {
            source.readUtf8(36).also {
                if (!source.exhausted()) throw java.net.ProtocolException("Unexpected marker size")
            }
        } catch (failure: java.io.IOException) {
            throw java.net.ProtocolException("Invalid marker response").apply { initCause(failure) }
        }
    }

    internal fun markerAddress(host: String): List<InetAddress> {
        if (host != HOST) throw UnknownHostException("Only the loopback marker address is allowed")
        return listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    }

    internal class MarkerEndpoint : AutoCloseable, EndpointPort {
        private val server = ServerSocket(0, 16, InetAddress.getByName(HOST))
        val port: Int = server.localPort
        override val marker = UUID.randomUUID().toString()
        val hits = AtomicInteger()
        override fun hitCount(): Int = hits.get()

        init {
            Thread({
                while (!server.isClosed) {
                    try {
                        server.accept().use(::serve)
                    } catch (_: java.io.IOException) {
                        if (server.isClosed) break
                    }
                }
            }, "ozero-gfvpn-smoke-endpoint").apply {
                isDaemon = true
                start()
            }
        }

        private fun serve(client: Socket) {
            client.soTimeout = TIMEOUT_MS
            val reader = client.getInputStream().bufferedReader()
            val request = reader.readLine()
            var line = reader.readLine()
            var headers = 0
            while (line != "" && line != null && headers++ < 16) line = reader.readLine()
            if (request != "GET /marker HTTP/1.1" || line != "") return
            val body = marker.toByteArray()
            hits.incrementAndGet()
            val responseHeaders = "HTTP/1.1 200 OK\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().apply {
                write(responseHeaders.toByteArray())
                write(body)
            }
        }

        override fun close() = server.close()
    }

    internal fun peerOutbound(markerPort: Int): JSONObject {
        require(markerPort in 1..65535)
        val allowMarker = JSONObject()
            .put("action", "allow")
            .put("network", "tcp")
            .put("ip", JSONArray().put("$HOST/32"))
            .put("port", markerPort)
        // GfVpnTrafficProbe uses these numeric HTTPS endpoints before publishing the session.
        val allowReadiness = JSONObject()
            .put("action", "allow")
            .put("network", "tcp")
            .put("ip", JSONArray().put("1.1.1.1/32").put("8.8.8.8/32"))
            .put("port", 443)
        // Xray v26.11.9 calls these finalRules. Deny every other destination.
        val denyOther = JSONObject().put("action", "block")
        val rules = JSONArray().put(allowMarker).put(allowReadiness).put(denyOther)
        return JSONObject().put("protocol", "freedom")
            .put("settings", JSONObject().put("finalRules", rules))
    }

    private class Peer(private val workspace: Path, markerPort: Int) : PeerPort {
        override val id = UUID.randomUUID().toString()
        override val port = ServerSocket(0, 1, InetAddress.getByName(HOST)).use { it.localPort }
        private var process: Process? = null
        private val binary = workspace.resolve("xray")
        private val config = workspace.resolve("peer.json")

        init {
            val resource = checkNotNull(GfVpnV2Runtime::class.java.getResourceAsStream(RESOURCE))
            resource.use { source -> Files.newOutputStream(binary).use { source.copyTo(it) } }
            Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwx------"))
            Files.createFile(
                config,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
            val settings = JSONObject()
                .put("clients", JSONArray().put(JSONObject().put("id", id)))
                .put("decryption", "none")
            val inbound = JSONObject()
                .put("listen", HOST)
                .put("port", port)
                .put("protocol", "vless")
                .put("settings", settings)
            val outbound = peerOutbound(markerPort)
            Files.writeString(
                config,
                JSONObject().put("log", JSONObject().put("loglevel", "none"))
                    .put("inbounds", JSONArray().put(inbound))
                    .put("outbounds", JSONArray().put(outbound)).toString(),
            )
        }

        override fun start() {
            check(process == null)
            val child = GfVpnV2Runtime.startParentBound(
                ProcessBuilder(binary.toString(), "run", "-c", config.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD),
            )
            process = child
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS.toLong())
            while (System.nanoTime() < deadline) {
                check(child.isAlive)
                if (canConnect(port)) return
                Thread.sleep(50)
            }
            error("Peer startup timed out")
        }

        override fun stop() {
            val child = process ?: return
            child.destroy()
            if (!child.waitFor(5, TimeUnit.SECONDS)) {
                child.destroyForcibly()
                check(child.waitFor(5, TimeUnit.SECONDS))
                error("Peer required forced termination")
            }
            process = null
            check(!canConnect(port))
        }
    }
}
