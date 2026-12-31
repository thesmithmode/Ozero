package ru.ozero.app.vpn.routing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import ru.ozero.commondns.DohResolver
import ru.ozero.commondns.DohResult
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetEntry
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** Private, bounded cache. A policy never starts with a missing or invalid rule-set. */
internal class AndroidRuleSetStore(
    private val directory: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val nowNanos: () -> Long = System::nanoTime,
    private val fetch: (String, File, Long) -> Unit = ::downloadRuleSet,
) : RoutingRuleSetFiles {
    private val prepareMutex = Mutex()
    private val validation = RuleSetValidationCache()

    override fun catalogPath(entry: RuleSetEntry): String? =
        fileFor(entry.url).takeIf(::valid)?.absolutePath

    override fun remotePath(remote: RemoteRuleSet): String? =
        fileFor(remote.url).takeIf(::valid)?.absolutePath

    suspend fun prepare(config: RoutingConfig) = prepareMutex.withLock {
        val urls = config.enabledGroups.flatMap { group ->
            group.sources.ruleSets.map { id -> requireNotNull(RuleSetCatalog.find(id)).url } +
                group.sources.remoteRuleSets.map(RemoteRuleSet::url)
        }.distinct()
        val deadline = nowNanos() + TimeUnit.MILLISECONDS.toNanos(BOOTSTRAP_TIMEOUT_MS)
        val (missing, cached) = urls.partition { !valid(fileFor(it)) }
        for (url in missing) {
            currentCoroutineContext().ensureActive()
            refresh(url, deadline, required = true)
        }
        for (url in cached) {
            currentCoroutineContext().ensureActive()
            if (!fresh(fileFor(url))) refresh(url, deadline, required = false)
        }
    }

    private suspend fun refresh(url: String, deadline: Long, required: Boolean) {
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - nowNanos())
        if (remaining <= 0) {
            check(!required && valid(fileFor(url))) { "Rule-set preparation timed out" }
            return
        }
        try {
            downloadAndPublish(url, minOf(remaining, DOWNLOAD_TIMEOUT_MS))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            check(!required && valid(fileFor(url))) { "Rule-set preparation failed" }
        }
    }

    private suspend fun downloadAndPublish(url: String, timeout: Long) {
        check(
            isUnlinkedEntry(directory) &&
                (directory.isDirectory || directory.mkdirs()) &&
                isUnlinkedEntry(directory),
        ) { "Rule-set storage unavailable" }
        val temporary = File.createTempFile("rules-", ".tmp", directory)
        try {
            fetch(url, temporary, timeout)
            currentCoroutineContext().ensureActive()
            check(validation.isValid(temporary)) { "Invalid rule-set" }
            check(temporary.setLastModified(nowMillis())) { "Rule-set storage unavailable" }
            check(isUnlinkedEntry(directory)) { "Rule-set storage unavailable" }
            currentCoroutineContext().ensureActive()
            val destination = fileFor(url)
            check(temporary.renameTo(destination)) { "Rule-set storage unavailable" }
        } finally {
            temporary.delete()
        }
    }

    private fun fresh(file: File): Boolean {
        val now = nowMillis()
        val modified = file.lastModified()
        return modified > 0 && modified <= now && now - modified < REFRESH_INTERVAL_MS
    }

    // Hash each lookup so identical timestamps and sizes cannot hide replacement.
    private fun valid(file: File): Boolean =
        isUnlinkedEntry(directory) && validation.isValid(file)

    private fun fileFor(url: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(directory, "$hash.srs")
    }

    companion object {
        internal const val MAX_RULE_SET_BYTES = 32 * 1024 * 1024
        internal const val REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1000L
        private const val BOOTSTRAP_TIMEOUT_MS = 60_000L
        private const val DOWNLOAD_TIMEOUT_MS = 30_000L
    }
}

/** Protect only the asset download socket while the startup lockdown is active. */
private object RuleSetSocketFactory : SocketFactory() {
    override fun createSocket(): Socket {
        val socket = Socket()
        if (VpnSocketProtectorHolder.isBound() && !VpnSocketProtectorHolder.protectSocket(socket)) {
            socket.close()
            throw java.io.IOException("Rule-set socket protection failed")
        }
        return socket
    }

    override fun createSocket(host: String, port: Int): Socket = throw java.io.IOException("Numeric address required")
    override fun createSocket(host: InetAddress, port: Int): Socket = connect(InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        throw java.io.IOException("Numeric address required")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        connect(InetSocketAddress(host, port), InetSocketAddress(local, localPort))

    private fun connect(remote: InetSocketAddress, local: InetSocketAddress? = null): Socket {
        val socket = createSocket()
        try {
            if (local != null) socket.bind(local)
            socket.connect(remote, 10_000)
            return socket
        } catch (failure: Exception) {
            socket.close()
            throw failure
        }
    }
}

/** Bootstrap the pinned DoH endpoint by address. No platform DNS is used for rule downloads. */
private val bootstrapDns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname != "cloudflare-dns.com") throw UnknownHostException("Unexpected resolver")
        return listOf(
            InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)),
            InetAddress.getByAddress(byteArrayOf(1, 0, 0, 1)),
        )
    }
}

private val bootstrapClient = OkHttpClient.Builder()
    .proxy(java.net.Proxy.NO_PROXY)
    .dns(bootstrapDns)
    .socketFactory(RuleSetSocketFactory)
    .certificatePinner(DohResolver.defaultPinner())
    .callTimeout(5, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

private val ruleSetDns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val answer = runBlocking {
            val resolver = DohResolver(client = bootstrapClient)
            val ipv4 = resolver.resolve(hostname)
            if (ipv4 is DohResult.Ok) ipv4 else resolver.resolveAAAA(hostname)
        }
        val addresses = (answer as? DohResult.Ok)?.addresses.orEmpty().mapNotNull { address ->
            try {
                // The DNS parser emits only numeric IPv4 or IPv6 addresses.
                if (address.contains(':')) {
                    InetAddress.getByName(address)
                } else {
                    val parts = address.split('.')
                    if (parts.size != 4) {
                        null
                    } else {
                        InetAddress.getByAddress(
                            parts.map { it.toInt().also { octet -> require(octet in 0..255) }.toByte() }.toByteArray(),
                        )
                    }
                }
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: UnknownHostException) {
                null
            }
        }
        if (addresses.isEmpty()) throw UnknownHostException("Rule-set resolution failed")
        return addresses
    }
}

private val ruleSetClient = OkHttpClient.Builder()
    .dns(ruleSetDns)
    .proxy(java.net.Proxy.NO_PROXY)
    .socketFactory(RuleSetSocketFactory)
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

internal fun downloadRuleSet(url: String, destination: File, timeoutMs: Long) =
    downloadRuleSet(url, destination, timeoutMs, ruleSetClient)

internal fun downloadRuleSet(url: String, destination: File, timeoutMs: Long, client: OkHttpClient) {
    require(url.startsWith("https://")) { "Rule-set URL must use HTTPS" }
    val call = client.newCall(Request.Builder().url(url).build())
    call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
    call.execute().use { response ->
        check(response.isSuccessful) { "Rule-set download failed" }
        val body = checkNotNull(response.body)
        check(body.contentLength() <= AndroidRuleSetStore.MAX_RULE_SET_BYTES) { "Rule-set is too large" }
        destination.outputStream().use { output ->
            body.byteStream().use { input ->
                copyRuleSet(input, output)
            }
        }
    }
}

internal fun copyRuleSet(input: InputStream, output: OutputStream) {
    val buffer = ByteArray(8192)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return
        total += count
        check(total <= AndroidRuleSetStore.MAX_RULE_SET_BYTES) { "Rule-set is too large" }
        output.write(buffer, 0, count)
    }
}
