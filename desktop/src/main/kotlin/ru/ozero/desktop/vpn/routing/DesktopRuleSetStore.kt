package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import ru.ozero.desktop.engines.gfvpn.isPublicSourceAddress
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind

/** Downloads one rule-set; the default goes over HTTPS with a bounded body. */
fun interface RuleSetFetcher {
    @Throws(IOException::class)
    fun fetch(url: String, maxBytes: Int): ByteArray

    @Throws(IOException::class)
    fun fetchWithTimeout(url: String, maxBytes: Int, timeoutMillis: Long): ByteArray = fetch(url, maxBytes)

    companion object {
        val Https = object : RuleSetFetcher {
            override fun fetch(url: String, maxBytes: Int): ByteArray =
                fetchWithTimeout(url, maxBytes, MAX_RULE_SET_REQUEST_MILLIS)

            override fun fetchWithTimeout(url: String, maxBytes: Int, timeoutMillis: Long): ByteArray =
                fetchRuleSetOverHttps(url, maxBytes, timeoutMillis)
        }
    }
}

private fun fetchRuleSetOverHttps(url: String, maxBytes: Int, timeoutMillis: Long): ByteArray {
    require(maxBytes in 1 until Int.MAX_VALUE) { "Rule-set size limit is invalid" }
    require(timeoutMillis in 1..MAX_RULE_SET_REQUEST_MILLIS) { "Rule-set timeout is invalid" }
    val initial = url.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid rule-set URL")
    require(isSafeRuleSetUrl(initial)) { "Unsafe rule-set URL" }
    val dnsQueryTimeout = minOf(6_000L, timeoutMillis / 2).coerceAtLeast(1)
    return DnsOverHttpsUpstreamResolver(callTimeoutMillis = dnsQueryTimeout).use { resolver ->
        fetchRuleSetRedirectChain(initial, maxBytes, timeoutMillis, resolver)
    }
}

private fun fetchRuleSetRedirectChain(
    initial: HttpUrl,
    maxBytes: Int,
    timeoutMillis: Long,
    resolver: DnsOverHttpsUpstreamResolver,
): ByteArray {
    var target = initial
    val startedAt = System.nanoTime()
    val totalNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    repeat(MAX_RULE_SET_REDIRECTS + 1) { redirectCount ->
        if (!isSafeRuleSetUrl(target)) ruleSetFailure("Unsafe rule-set redirect")
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(totalNanos - (System.nanoTime() - startedAt))
        if (remainingMillis <= 0) ruleSetFailure("Rule-set download timed out")
        ruleSetResponse(target, remainingMillis, resolver).use { response ->
            if (response.code in REDIRECT_CODES) {
                if (redirectCount == MAX_RULE_SET_REDIRECTS) {
                    ruleSetFailure("Too many rule-set redirects")
                }
                target = resolveRuleSetRedirect(response)
            } else {
                return readRuleSetResponse(response, maxBytes)
            }
        }
    }
    ruleSetFailure("Rule-set download failed")
}

private fun ruleSetResponse(
    target: HttpUrl,
    timeoutMillis: Long,
    resolver: DnsOverHttpsUpstreamResolver,
): okhttp3.Response {
    val request = Request.Builder().url(target).header("User-Agent", "Ozero-Desktop-RuleSets/1").get().build()
    val client = ruleSetHttpClient.newBuilder().dns(publicRuleSetDns(resolver.asOkHttpDns())).build()
    return client.newCall(request).apply { timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS) }.execute()
}

private fun resolveRuleSetRedirect(response: okhttp3.Response): HttpUrl {
    val location = response.header("Location") ?: ruleSetFailure("Rule-set redirect has no location")
    val target = response.request.url.resolve(location) ?: ruleSetFailure("Invalid rule-set redirect")
    if (!isSafeRuleSetUrl(target)) ruleSetFailure("Unsafe rule-set redirect")
    return target
}

private fun readRuleSetResponse(response: okhttp3.Response, maxBytes: Int): ByteArray {
    if (response.code != 200) ruleSetFailure("Rule-set download failed: HTTP ${response.code}")
    val body = response.body ?: ruleSetFailure("Rule-set response has no body")
    if (body.contentLength() > maxBytes) ruleSetFailure("Rule-set exceeds the size limit")
    val bytes = body.byteStream().use { it.readNBytes(maxBytes + 1) }
    if (bytes.size > maxBytes) ruleSetFailure("Rule-set exceeds the size limit")
    return bytes
}

private fun ruleSetFailure(message: String): Nothing = throw IOException(message)

/** Resolve each request once, then let OkHttp connect only to the public addresses returned here. */
internal fun publicRuleSetDns(delegate: Dns): Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = delegate.lookup(hostname)
        return resolved.filter { isPublicSourceAddress(it.hostAddress) }
            .distinctBy(InetAddress::getHostAddress)
            .takeIf { it.isNotEmpty() }
            ?: throw UnknownHostException("Rule-set host has no public address")
    }
}

internal fun isSafeRuleSetUri(uri: URI): Boolean =
    uri.isAbsolute && uri.scheme.equals("https", ignoreCase = true) && safeRuleSetUriAuthority(uri)

private fun safeRuleSetUriAuthority(uri: URI): Boolean {
    val host = uri.host?.takeIf(String::isNotBlank) ?: return false
    if (uri.userInfo != null || uri.fragment != null) return false
    if (uri.port !in -1..65535 || uri.port == 0) return false
    return isPublicRuleSetHost(host)
}

internal fun isSafeRuleSetUrl(url: HttpUrl): Boolean = url.isHttps && safeRuleSetUrlAuthority(url)

private fun safeRuleSetUrlAuthority(url: HttpUrl): Boolean =
    url.username.isEmpty() && url.password.isEmpty() && url.fragment == null && isPublicRuleSetHost(url.host)

private fun packagedRegionFileName(remote: RemoteRuleSet): String? {
    val url = remote.url.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.host != "raw.githubusercontent.com" || url.port != 443) return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    if (url.query != null || url.fragment != null) return null
    return when (remote.kind) {
        RuleSetKind.IP -> {
            val code = Regex("/Loyalsoldier/geoip/release/srs/([a-z]{2})\\.srs")
                .matchEntire(url.encodedPath)?.groupValues?.getOrNull(1) ?: return null
            "region-geoip-$code.srs".takeIf { remote.id == "region-geoip-$code" }
        }
        RuleSetKind.DOMAIN -> packagedGeositeFileName(remote, url.encodedPath)
    }
}

private fun packagedGeositeFileName(remote: RemoteRuleSet, path: String): String? = when (remote.id) {
    "region-geosite-cn" -> "region-geosite-cn.srs".takeIf {
        path == "/MetaCubeX/meta-rules-dat/$GEOSITE_SOURCE_COMMIT/geo/geosite/cn.srs"
    }
    "region-geosite-ir" -> "region-geosite-ir.srs".takeIf {
        path == "/MetaCubeX/meta-rules-dat/$GEOSITE_SOURCE_COMMIT/geo/geosite/category-ir.srs"
    }
    else -> null
}

private const val GEOSITE_SOURCE_COMMIT = "96515f9ae379c7d22e6a0c6d09ce1c744dc73968"

private fun isPublicRuleSetHost(hostname: String): Boolean {
    val host = hostname.removeSurrounding("[", "]")
    if (host.any(Char::isWhitespace) || host.endsWith('.')) return false
    val numeric = host.contains(':') || host.all { it.isDigit() || it == '.' }
    if (!numeric) return true
    return isPublicSourceAddress(host)
}

private val ruleSetHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .callTimeout(60, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

private const val MAX_RULE_SET_REDIRECTS = 5
internal const val MAX_RULE_SET_REQUEST_MILLIS = 60_000L
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

private data class PackagedRegionRuleSet(val path: String?, val classpathResource: Boolean)

private fun parseInstant(value: String): Instant? =
    if (value.isEmpty()) {
        null
    } else {
        try {
            Instant.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }
    }

/** Validates a staged binary list before it can replace the cached version. */
fun interface RuleSetValidator : AutoCloseable {
    @Throws(IOException::class)
    fun validate(path: Path)

    @Throws(IOException::class)
    fun validateWithTimeout(path: Path, timeoutMillis: Long) = validate(path)

    override fun close() {}
}

/** Result of one refresh, shown on the «Списки правил» screen. */
data class RuleSetUpdateReport(
    val updated: List<String>,
    /** Lists whose download failed or was invalid; the previous version (cached or packaged) stays in use. */
    val failed: Map<String, String>,
)

/** One row of the «Списки правил» screen. */
data class RuleSetStatus(
    val fileName: String,
    val title: String,
    val source: Source,
    val updatedAt: Instant?,
    val sizeBytes: Long?,
    val sha256: String?,
) {
    enum class Source { CACHE, PACKAGE, MISSING }
}

/**
 * Local rule-set files: packaged lists in [bundledDirectory] (`/usr/lib/ozero/rulesets` on Linux) and a private
 * cache in the user state directory that is refreshed daily. A refreshed file replaces the cached one only after
 * it passed the size, magic and native decoder checks. Failed updates retain the previous version.
 * The cache directory name ends with `ozero/rulesets`, the only user location the root helper accepts.
 */
class DesktopRuleSetStore(
    val cacheDirectory: Path,
    private val bundledDirectory: Path? = defaultBundledDirectory(),
    private val fetcher: RuleSetFetcher = RuleSetFetcher.Https,
    private val validatorFactory: () -> RuleSetValidator = { SingboxRuleSetValidator() },
    private val remoteCacheLimit: Long = MAX_REMOTE_CACHE_BYTES,
    private val resourceReader: (String) -> InputStream? = { resource ->
        DesktopRuleSetStore::class.java.getResourceAsStream(resource)
    },
    private val startupPrepareBudgetMillis: Long = STARTUP_PREPARE_BUDGET_MS,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val ruleSetMove: (Path, Path) -> Unit = ::moveRuleSetFile,
    private val clock: () -> Instant = Instant::now,
) : RoutingRuleSetFiles, DesktopRuleSetPreparation {
    init {
        require(cacheDirectory.isAbsolute && cacheDirectory.normalize().endsWith(Path.of("ozero", "rulesets"))) {
            "The rule-set cache must be an absolute ozero/rulesets directory"
        }
        require(startupPrepareBudgetMillis in 1..STARTUP_PREPARE_BUDGET_MS) {
            "The startup rule-set preparation budget is invalid"
        }
    }

    private val stateFile = cacheDirectory.resolve(STATE_FILE)

    override fun catalogPath(entry: RuleSetEntry): String? = withCatalogReadLock {
        val replacements = CatalogRuleSetReplacement(ruleSetMove)
        val target = cacheDirectory.resolve(entry.cacheFileName)
        val state = if (replacements.hasPending(target)) readStateForRecovery(stateFile, FILES) else readState()
        val metadata = state.optJSONObject(FILES)?.optJSONObject(entry.cacheFileName)
        replacements.recover(target, metadata)
        catalogCachePath(entry.cacheFileName, metadata)
            ?: bundledDirectory?.takeIf { entry.bundled }?.let { validFile(it.resolve(entry.fileName)) }
            ?: entry.takeIf(RuleSetEntry::bundled)?.let(::materializeBundledResource)
    }

    override fun remotePath(remote: RemoteRuleSet): String? = withCatalogReadLock {
        val fileName = remoteFileName(remote)
        val metadata = readState().optJSONObject(FILES)?.optJSONObject(fileName)
        val cached = metadata?.takeIf { it.optString("url") == remote.url }?.let { remoteCachePath(fileName, it) }
        cached ?: packagedRegionRuleSet(remote, materializeClasspath = true)?.path
    }

    /** Time of the last refresh that downloaded at least one list, or null if none did (a failed refresh is retried). */
    @Synchronized
    fun lastUpdate(): Instant? = withCatalogReadLock { parseInstant(readState().optString(LAST_UPDATE)) }

    @Synchronized
    fun isUpdateDue(): Boolean = lastUpdate()?.let { Duration.between(it, clock()) >= UPDATE_INTERVAL } ?: true

    private fun <T> withCatalogReadLock(waitMillis: Long = STARTUP_CACHE_LOCK_WAIT_MS, action: () -> T): T {
        val acquired = try {
            PUBLICATION_LOCK.tryLock(waitMillis, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Routing rule-set cache access was cancelled.", interrupted)
        }
        if (!acquired) throw IOException("Routing rule-set cache is busy; retry the operation.")
        return try {
            action()
        } finally {
            PUBLICATION_LOCK.unlock()
        }
    }

    /** Ensure every enabled list has a validated file before policy startup can acquire routes. */
    override fun prepare(config: RoutingConfig) {
        if (config.enabledGroups.none { it.sources.ruleSets.isNotEmpty() || it.sources.remoteRuleSets.isNotEmpty() }) {
            return
        }
        val deadlineNanos = monotonicNanos() + TimeUnit.MILLISECONDS.toNanos(startupPrepareBudgetMillis)
        fun missing() = withCatalogReadLock(
            minOf(
                STARTUP_CACHE_LOCK_WAIT_MS,
                TimeUnit.NANOSECONDS.toMillis(deadlineNanos - monotonicNanos()).coerceAtLeast(1),
            ),
        ) { missingCatalogRuleSets(config) to missingRemote(config) }
        var (catalog, remote) = missing()
        if (catalog.isEmpty() && remote.isEmpty()) return
        val lockWaitMillis = minOf(
            STARTUP_CACHE_LOCK_WAIT_MS,
            TimeUnit.NANOSECONDS.toMillis(deadlineNanos - monotonicNanos()).coerceAtLeast(1),
        )
        val acquired = try {
            REMOTE_CACHE_LOCK.tryLock(lockWaitMillis, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Routing rule-set preparation was cancelled while waiting for cache access.", interrupted)
        }
        if (!acquired) throw IOException("Routing rule-set preparation is busy; retry the connection.")
        try {
            if (Thread.currentThread().isInterrupted) throw IOException("Routing rule-set preparation was cancelled.")
            val current = missing()
            catalog = current.first
            remote = current.second
            if (catalog.size + remote.size > MAX_STARTUP_RULESET_DOWNLOADS) {
                throw IOException("Too many missing routing rule-sets to prepare before connection.")
            }
            if (catalog.isNotEmpty() || remote.isNotEmpty()) {
                val wanted = catalog.map { it.cacheFileName to it.url } + remote.map { remoteFileName(it) to it.url }
                updateFiles(wanted, advanceSchedule = false, deadlineNanos = deadlineNanos)
                if (monotonicNanos() >= deadlineNanos) {
                    throw IOException("Rule-set preparation deadline expired.")
                }
            }
            val remaining = missing()
            val unavailable = remaining.first.map(RuleSetEntry::id) + remaining.second.map(RemoteRuleSet::id)
            if (unavailable.isNotEmpty()) {
                throw IOException("Required routing rule-sets could not be prepared: ${unavailable.joinToString(", ")}")
            }
        } finally {
            REMOTE_CACHE_LOCK.unlock()
        }
    }

    /** Lists a refresh downloads: every packaged list plus any other list or remote URL used by [config]. */
    fun wanted(config: RoutingConfig): List<Pair<String, String>> {
        val used = config.enabledGroups.flatMap { it.sources.ruleSets }.toSet()
        val catalog = RuleSetCatalog.entries.filter { it.bundled || it.id in used }.map { it.cacheFileName to it.url }
        val remote = config.enabledGroups.flatMap { it.sources.remoteRuleSets }.distinctBy { it.id }.map {
            remoteFileName(it) to
                it.url
        }
        return catalog + remote
    }

    /** Downloads [wanted] lists; never removes a working file. */
    fun update(config: RoutingConfig): RuleSetUpdateReport {
        return REMOTE_CACHE_LOCK.withLock { updateFiles(wanted(config), advanceSchedule = true) }
    }

    fun updateMissingRemote(remotes: List<RemoteRuleSet>): RuleSetUpdateReport =
        REMOTE_CACHE_LOCK.withLock {
            updateFiles(remotes.map { remoteFileName(it) to it.url }, advanceSchedule = false)
        }

    private fun updateFiles(
        wanted: List<Pair<String, String>>,
        advanceSchedule: Boolean,
        deadlineNanos: Long? = null,
    ): RuleSetUpdateReport {
        Files.createDirectories(cacheDirectory)
        val replacements = CatalogRuleSetReplacement(ruleSetMove)
        val state = withCatalogReadLock {
            val pending = RuleSetCatalog.entries.any {
                replacements.hasPending(cacheDirectory.resolve(it.cacheFileName))
            }
            val current = if (pending) readStateForRecovery(stateFile, FILES) else readState()
            val files = current.optJSONObject(FILES) ?: JSONObject()
            RuleSetCatalog.entries.forEach { entry ->
                replacements.recover(
                    cacheDirectory.resolve(entry.cacheFileName), files.optJSONObject(entry.cacheFileName),
                )
            }
            current
        }
        val staged = mutableListOf<StagedRuleSet>()
        val loader = CatalogRuleSetLoader(cacheDirectory, fetcher, monotonicNanos)
        val failed = linkedMapOf<String, String>()
        try {
            loader.stageAll(wanted, deadlineNanos, validatorFactory, staged, failed) { name, hash, bytes ->
                val wait = deadlineNanos?.let {
                    TimeUnit.NANOSECONDS.toMillis(it - monotonicNanos()).coerceAtLeast(1)
                        .coerceAtMost(STARTUP_CACHE_LOCK_WAIT_MS)
                } ?: STARTUP_CACHE_LOCK_WAIT_MS
                withCatalogReadLock(wait) {
                    matchesValidatedCache(name, hash, bytes, state.optJSONObject(FILES))
                }
            }
            if (Thread.currentThread().isInterrupted) throw IOException("Rule-set preparation was cancelled.")
            val publicationWait = deadlineNanos?.let {
                TimeUnit.NANOSECONDS.toMillis(it - monotonicNanos()).coerceAtLeast(1)
                    .coerceAtMost(STARTUP_CACHE_LOCK_WAIT_MS)
            } ?: STARTUP_CACHE_LOCK_WAIT_MS
            val updated = withCatalogReadLock(publicationWait) {
                val files = state.optJSONObject(FILES) ?: JSONObject()
                RuleSetBatchPublication(replacements).publish(staged, files, failed, ::publishStaged) {
                    state.put(FILES, it)
                    if (advanceSchedule) state.put(LAST_UPDATE, clock().toString())
                    writeAtomically(stateFile, state.toString(2).toByteArray(Charsets.UTF_8))
                }
            }
            return RuleSetUpdateReport(updated, failed)
        } finally {
            staged.forEach { Files.deleteIfExists(it.path) }
        }
    }

    private fun publishStaged(
        item: StagedRuleSet,
        files: JSONObject,
        replacements: CatalogRuleSetReplacement,
        remotePublication: RemoteRuleSetPublication,
    ) {
        val previous = files.optJSONObject(item.fileName)
        val isRemote = item.fileName.startsWith("remote-")
        val targetName = if (isRemote) versionedRemoteName(item.fileName, item.hash) else item.fileName
        val target = cacheDirectory.resolve(targetName)
        val unchanged =
            previous?.optBoolean("validated", false) == true &&
                previous.optString("sha256") == item.hash &&
                validFile(target) != null &&
                Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS).use { existing ->
                    Files.newInputStream(item.path, LinkOption.NOFOLLOW_LINKS).use { staged ->
                        existing.readNBytes(MAX_BYTES + 1).contentEquals(staged.readNBytes(MAX_BYTES + 1))
                    }
                }
        if (!unchanged) {
            if (isRemote) {
                checkRemoteCacheCapacity(cacheDirectory, remoteCacheLimit, item.size)
                remotePublication.publish(item.path, target)
            } else {
                replacements.replace(item.path, target, catalogCachePath(item.fileName, previous) != null)
            }
        }
        files.put(
            item.fileName,
            JSONObject().put("sha256", item.hash).put("size", item.size)
                .put("url", item.url).put("validated", true).put("updatedAt", clock().toString()),
        )
    }

    private fun matchesValidatedCache(fileName: String, hash: String, bytes: ByteArray, files: JSONObject?): Boolean {
        val previous = files?.optJSONObject(fileName) ?: return false
        if (!previous.optBoolean("validated", false) || previous.optString("sha256") != hash) return false
        val targetName = if (fileName.startsWith("remote-")) versionedRemoteName(fileName, hash) else fileName
        val target = cacheDirectory.resolve(targetName)
        if (validFile(target) == null) return false
        return Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(MAX_BYTES + 1).contentEquals(bytes)
        }
    }

    /** Status rows for every catalog list in use or packaged, and every remote list in [config]. */
    fun status(config: RoutingConfig): List<RuleSetStatus> = withCatalogReadLock {
        val replacements = CatalogRuleSetReplacement(ruleSetMove)
        val pending = RuleSetCatalog.entries.any { replacements.hasPending(cacheDirectory.resolve(it.cacheFileName)) }
        val state = if (pending) readStateForRecovery(stateFile, FILES) else readState()
        val files = state.optJSONObject(FILES) ?: JSONObject()
        val used = config.groups.flatMap { it.sources.ruleSets }.toSet()
        fun row(
            fileName: String,
            title: String,
            cached: String?,
            metadata: JSONObject?,
            packaged: Path?,
            packagedResource: Boolean,
        ): RuleSetStatus = when {
            cached != null -> RuleSetStatus(
                fileName,
                title,
                RuleSetStatus.Source.CACHE,
                metadata?.optString("updatedAt")?.let(::parseInstant),
                Files.size(Path.of(cached)),
                metadata?.optString("sha256")?.takeIf(String::isNotEmpty),
            )
            packaged != null && validFile(packaged) != null ->
                RuleSetStatus(fileName, title, RuleSetStatus.Source.PACKAGE, null, Files.size(packaged), null)
            packagedResource -> RuleSetStatus(fileName, title, RuleSetStatus.Source.PACKAGE, null, null, null)
            else -> RuleSetStatus(fileName, title, RuleSetStatus.Source.MISSING, null, null, null)
        }

        val catalog = RuleSetCatalog.entries.filter { it.bundled || it.id in used }.map { entry ->
            val metadata = files.optJSONObject(entry.cacheFileName)
            replacements.recover(cacheDirectory.resolve(entry.cacheFileName), metadata)
            row(
                entry.cacheFileName,
                entry.title,
                catalogCachePath(entry.cacheFileName, metadata),
                metadata,
                entry.takeIf { it.bundled }?.let { bundledDirectory?.resolve(it.fileName) },
                entry.bundled &&
                    readPackagedRuleSet(
                        resourceReader,
                        "/rulesets/${entry.fileName}",
                        MAX_BYTES,
                    ) != null,
            )
        }
        val remote = config.groups.flatMap { it.sources.remoteRuleSets }.distinctBy { it.id }.map { remote ->
            val fileName = remoteFileName(remote)
            val metadata = files.optJSONObject(fileName)
            val cached = metadata?.takeIf { it.optString("url") == remote.url }
                ?.let { remoteCachePath(fileName, it) }
            val packaged = packagedRegionRuleSet(remote, materializeClasspath = false)
            row(
                fileName,
                remote.url,
                cached,
                metadata,
                packaged?.path?.let { Path.of(it) },
                packaged?.classpathResource == true,
            )
        }
        catalog + remote
    }

    private fun materializeBundledResource(entry: RuleSetEntry): String? {
        val bytes = readPackagedRuleSet(resourceReader, "/rulesets/${entry.fileName}", MAX_BYTES) ?: return null
        return try {
            val digest = sha256(bytes)
            val target = cacheDirectory.resolve("bundled-$digest-${entry.fileName}")
            val existing = validFile(target)
            if (
                existing != null &&
                Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS).use {
                    it.readNBytes(MAX_BYTES + 1).contentEquals(bytes)
                }
            ) {
                return existing
            }
            Files.createDirectories(cacheDirectory)
            writeAtomically(target, bytes)
            validFile(target)
        } catch (_: IOException) {
            null
        }
    }

    private fun packagedRegionRuleSet(remote: RemoteRuleSet, materializeClasspath: Boolean): PackagedRegionRuleSet? {
        val fileName = packagedRegionFileName(remote) ?: return null
        bundledDirectory?.let { validFile(it.resolve(fileName)) }?.let { return PackagedRegionRuleSet(it, false) }
        val bytes = readPackagedRuleSet(resourceReader, "/rulesets/$fileName", MAX_BYTES) ?: return null
        if (!materializeClasspath) return PackagedRegionRuleSet(null, true)
        return try {
            val digest = sha256(bytes)
            val target = cacheDirectory.resolve("bundled-$digest-$fileName")
            val existing = validFile(target)
            if (
                existing != null &&
                Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS).use {
                    it.readNBytes(MAX_BYTES + 1).contentEquals(bytes)
                }
            ) {
                return PackagedRegionRuleSet(existing, true)
            }
            Files.createDirectories(cacheDirectory)
            writeAtomically(target, bytes)
            validFile(target)?.let { PackagedRegionRuleSet(it, true) }
        } catch (_: IOException) {
            null
        }
    }

    private fun remoteCachePath(fileName: String, metadata: JSONObject?): String? {
        val hash = metadata?.optString("sha256") ?: return null
        if (!hash.matches(Regex("[0-9a-f]{64}"))) return null
        return validRemoteFile(cacheDirectory.resolve(versionedRemoteName(fileName, hash)), metadata)
            ?: validRemoteFile(cacheDirectory.resolve(fileName), metadata)
    }

    private fun catalogCachePath(fileName: String, metadata: JSONObject?): String? {
        val path = cacheDirectory.resolve(fileName)
        val hash = metadata?.optString("sha256").orEmpty()
        // Older caches have no digest. Once recorded, the digest must match the file.
        return if (hash.isEmpty()) validFile(path) else validRemoteFile(path, metadata)
    }

    private fun readState(): JSONObject = try {
        if (Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            JSONObject(Files.readString(stateFile))
        } else {
            JSONObject()
        }
    } catch (_: Exception) {
        JSONObject()
    }

    private fun writeAtomically(
        target: Path,
        bytes: ByteArray,
        replace: (Path, Path) -> Unit = ::moveRuleSetFile,
        validate: (Path) -> Unit = {},
    ) {
        val temporary = Files.createTempFile(cacheDirectory, ".rule-set-", ".srs")
        try {
            Files.write(temporary, bytes)
            validate(temporary)
            replace(temporary, target)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    companion object {
        const val MAX_BYTES = 32 * 1024 * 1024
        internal const val MAX_REMOTE_CACHE_BYTES = 512L * 1024 * 1024
        private val REMOTE_CACHE_LOCK = ReentrantLock()
        private val PUBLICATION_LOCK = ReentrantLock()
        private const val STARTUP_CACHE_LOCK_WAIT_MS = 5_000L
        const val REMOTE_CACHE_FULL_MESSAGE = "Кэш удалённых списков заполнен; обновление отложено."
        private const val MAX_STARTUP_RULESET_DOWNLOADS = 8
        private const val STARTUP_PREPARE_BUDGET_MS = 90_000L
        internal const val MAX_RULE_SET_VALIDATION_MILLIS = 30_000L
        val UPDATE_INTERVAL: Duration = Duration.ofHours(24)
        const val LINUX_BUNDLED_DIRECTORY = "/usr/lib/ozero/rulesets"
        private const val STATE_FILE = "state.json"
        private const val FILES = "files"
        private const val LAST_UPDATE = "lastUpdate"

        fun remoteFileName(remote: RemoteRuleSet): String = "remote-${remote.id}.srs"

        private fun versionedRemoteName(fileName: String, hash: String): String =
            "remote-${sha256("$fileName:$hash".toByteArray(Charsets.UTF_8))}.srs"

        fun defaultBundledDirectory(osName: String = System.getProperty("os.name").orEmpty()): Path? =
            if (osName.startsWith("Linux", ignoreCase = true)) Path.of(LINUX_BUNDLED_DIRECTORY) else null

        fun isRuleSet(bytes: ByteArray): Boolean =
            bytes.size >= 3 &&
                bytes[0] == 'S'.code.toByte() &&
                bytes[1] == 'R'.code.toByte() &&
                bytes[2] == 'S'.code.toByte()

        private fun validFile(path: Path): String? = try {
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) in 3..MAX_BYTES.toLong()) {
                val header = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(3) }
                if (isRuleSet(header)) path.toAbsolutePath().normalize().toString() else null
            } else {
                null
            }
        } catch (_: IOException) {
            null
        }

        private fun validRemoteFile(path: Path, metadata: JSONObject?): String? {
            return try {
                val valid = validFile(path) ?: return null
                val expected = metadata?.optString("sha256")?.takeIf { it.isNotEmpty() } ?: return null
                val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
                valid.takeIf { bytes.size <= MAX_BYTES && sha256(bytes) == expected }
            } catch (_: IOException) {
                null
            }
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

private fun checkRemoteCacheCapacity(cacheDirectory: Path, remoteCacheLimit: Long, newSize: Int) {
    val currentSize = Files.newDirectoryStream(cacheDirectory, "remote-*.srs").use { entries ->
        entries.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.sumOf { Files.size(it) }
    }
    if (currentSize > remoteCacheLimit - newSize) {
        throw IOException(DesktopRuleSetStore.REMOTE_CACHE_FULL_MESSAGE)
    }
}

private fun DesktopRuleSetStore.missingCatalogRuleSets(config: RoutingConfig): List<RuleSetEntry> =
    config.enabledGroups.flatMap { it.sources.ruleSets }.distinct().mapNotNull { id ->
        val entry = RuleSetCatalog.find(id) ?: throw IOException("Unknown routing rule-set: $id")
        entry.takeIf { catalogPath(it) == null }
    }

/** Fetch only active remote lists whose cached URL does not match the current definition. */
internal fun DesktopRuleSetStore.missingRemote(config: RoutingConfig): List<RemoteRuleSet> = config.enabledGroups
    .flatMap { it.sources.remoteRuleSets }.distinctBy { it.id }.filter { remotePath(it) == null }

private fun readPackagedRuleSet(
    resourceReader: (String) -> java.io.InputStream?,
    resourcePath: String,
    maximumBytes: Int,
): ByteArray? = try {
    val bytes = resourceReader(resourcePath)?.use { it.readNBytes(maximumBytes + 1) }
    bytes?.takeIf { it.size <= maximumBytes && DesktopRuleSetStore.isRuleSet(it) }
} catch (_: IOException) {
    null
}

private fun readStateForRecovery(stateFile: Path, filesKey: String): JSONObject {
    if (Files.notExists(stateFile, LinkOption.NOFOLLOW_LINKS)) return JSONObject()
    if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Rule-set metadata is unavailable")
    }
    return try {
        JSONObject(Files.readString(stateFile)).also { state ->
            if (state.has(filesKey) && state.optJSONObject(filesKey) == null) {
                invalidRuleSetMetadata()
            }
            val files = state.optJSONObject(filesKey)
            RuleSetCatalog.entries.forEach { entry ->
                if (files?.has(entry.cacheFileName) == true && files.optJSONObject(entry.cacheFileName) == null) {
                    invalidRuleSetMetadata()
                }
            }
        }
    } catch (failure: Exception) {
        throw IOException("Rule-set metadata is unavailable", failure)
    }
}

private fun invalidRuleSetMetadata(): Nothing = throw IOException("Invalid rule-set metadata")
