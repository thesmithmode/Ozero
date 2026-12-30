package ru.ozero.singboxsubscription

import android.util.Log
import androidx.room.withTransaction
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.BeanSupportError
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxfmt.collectSubscriptionCandidates
import ru.ozero.singboxfmt.isSubscriptionConfirmationAccepted
import ru.ozero.singboxfmt.isSubscriptionExpired
import ru.ozero.singboxfmt.normalizeSingboxTransport
import ru.ozero.singboxfmt.protocolLabel
import ru.ozero.singboxfmt.requiresSubscriptionConfirmation
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.parser.Base64BundleParser
import ru.ozero.singboxsubscription.parser.RawShareLinksParser
import ru.ozero.singboxsubscription.parser.SubscriptionInfoParser

class RawUpdater(
    private val okHttpClient: OkHttpClient,
    private val groupDao: SubscriptionGroupDao,
    private val profileDao: ProxyProfileDao,
    private val systemCaOkHttpClient: OkHttpClient = okHttpClient,
    private val insecureOkHttpClient: OkHttpClient = okHttpClient,
    private val database: SingboxDatabase? = null,
    private val reconcileCommittedSelections: suspend () -> Unit = {},
    private val fallbackClient: (OkHttpClient) -> OkHttpClient? = { null },
) {
    private val refreshLocks = ConcurrentHashMap<Long, Mutex>()

    suspend fun refresh(group: SubscriptionGroup, allowInsecureRetry: Boolean = false): Result<Int> =
        refreshLocked(group, allowInsecureRetry, scheduled = false)

    suspend fun refreshIfDue(group: SubscriptionGroup): Result<Int> =
        refreshLocked(group, allowInsecureRetry = false, scheduled = true)

    private suspend fun refreshLocked(
        requested: SubscriptionGroup,
        allowInsecureRetry: Boolean,
        scheduled: Boolean,
    ): Result<Int> = refreshLocks.computeIfAbsent(requested.id) { Mutex() }.withLock {
        withContext(Dispatchers.IO) {
            reconcileSelections().exceptionOrNull()?.let { return@withContext Result.failure(it) }
            val group = beginRefresh(requested, scheduled)
            when {
                group != null -> downloadAndCommit(group, allowInsecureRetry)
                scheduled -> Result.success(0)
                else -> Result.failure(SubscriptionRefreshStaleException())
            }
        }
    }

    private suspend fun downloadAndCommit(
        group: SubscriptionGroup,
        allowInsecureRetry: Boolean,
    ): Result<Int> {
        val lastAttemptAt = group.lastAttemptAt
        val refreshGeneration = group.refreshGeneration
        var committedRefresh = false
        Log.i(
            TAG,
            "refresh started groupId=${group.id} generation=$refreshGeneration " +
                "tlsMode=${group.subscriptionTlsMode(allowInsecureRetry)}",
        )
        val result = runCatching<Int> {
            val request = Request.Builder()
                .url(group.subscriptionUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/plain, application/json, application/yaml, text/yaml, */*")
                .build()
            val first = executeRequest(group, request, allowInsecureRetry)
            Log.i(
                TAG,
                "refresh response groupId=${group.id} generation=$refreshGeneration " +
                    "http=${first.code} bodyChars=${first.body.length}",
            )
            val (response, profiles) = confirmSnapshot(group, request, allowInsecureRetry, first)
            val subInfo = SubscriptionInfoParser.parse(response.userInfo)
            val profilesWithStableIds = profiles
            val currentGroup = groupDao.getById(group.id)
                ?: group.copy(lastAttemptAt = lastAttemptAt, refreshGeneration = refreshGeneration)
            val usedBytes = subInfo?.let { it.uploadBytes + it.downloadBytes } ?: currentGroup.bytesUsed
            val remainingBytes = subInfo?.let {
                maxOf(0L, it.totalBytes - it.uploadBytes - it.downloadBytes)
            } ?: currentGroup.bytesRemaining
            val updatedGroup = currentGroup.copy(
                lastUpdated = System.currentTimeMillis(),
                lastAttemptAt = lastAttemptAt,
                lastRefreshErrorCode = null,
                lastServerCount = profilesWithStableIds.size,
                bytesUsed = usedBytes,
                bytesRemaining = remainingBytes,
                expiryDate = subInfo?.expiryTimestamp ?: currentGroup.expiryDate,
            )
            val committed = commitProfiles(group.id, refreshGeneration, profilesWithStableIds, updatedGroup)
            if (!committed) {
                Log.i(TAG, "refresh superseded groupId=${group.id} generation=$refreshGeneration")
                return@runCatching 0
            }
            committedRefresh = true
            Log.i(
                TAG,
                "refresh committed groupId=${group.id} generation=$refreshGeneration " +
                    "servers=${profilesWithStableIds.size}",
            )
            profilesWithStableIds.size
        }.recoverCatching { e ->
            throw normalizeError(e)
        }
        result.exceptionOrNull()?.let { failure ->
            if (failure is CancellationException) throw failure
        }
        result.exceptionOrNull()?.let { failure ->
            recordRefreshFailure(group.id, refreshGeneration, lastAttemptAt, failure)
        }
        if (result.isSuccess && committedRefresh) {
            return reconcileSelections().map { result.getOrThrow() }
        }
        return result
    }

    private suspend fun confirmSnapshot(
        group: SubscriptionGroup,
        request: Request,
        allowInsecureRetry: Boolean,
        first: SubscriptionResponse,
    ): Pair<SubscriptionResponse, List<ProxyProfile>> {
        val firstExpiry = SubscriptionInfoParser.parse(first.userInfo)?.expiryTimestamp ?: 0L
        if (isSubscriptionExpired(firstExpiry, System.currentTimeMillis())) return first to emptyList()
        val profiles = retainStableIds(group.id, parseProfiles(group.id, first.body))
        val history = groupDao.getById(group.id)
        if (history == null || history.lastUpdated <= 0 || history.subscriptionUrl != group.subscriptionUrl) {
            return first to profiles
        }
        val previous = profileDao.getByGroupIdLimited(group.id, MAX_PROFILES_PER_GROUP)
        val suspicious = requiresSubscriptionConfirmation(
            previous.map { it.id },
            profiles.map { it.id },
            false,
            false,
        )
        if (!suspicious) return first to profiles
        val requestAgain = request.newBuilder().header("Cache-Control", "no-cache").build()
        val second = executeRequest(group, requestAgain, allowInsecureRetry)
        val confirmedExpiry = SubscriptionInfoParser.parse(second.userInfo)?.expiryTimestamp ?: 0L
        if (isSubscriptionExpired(confirmedExpiry, System.currentTimeMillis())) return second to emptyList()
        val confirmed = parseProfiles(group.id, second.body)
        if (!isSubscriptionConfirmationAccepted(
                profiles.map { it.confirmationConfig() },
                confirmed.map { it.confirmationConfig() },
                false,
                isSubscriptionExpired(confirmedExpiry, System.currentTimeMillis()),
            )
        ) {
            throw IOException("Subscription confirmation did not match")
        }
        return second to retainStableIds(group.id, confirmed)
    }

    private fun parseProfiles(groupId: Long, body: String): List<ProxyProfile> {
        var rejectedModern = 0
        val parsedBeans = Base64BundleParser.parse(body) { rejectedModern++ }
            .ifEmpty { RawShareLinksParser.parseSubscription(body) { rejectedModern++ } }
        if (rejectedModern > 0) {
            Log.w(TAG, "subscription rejected unsupported modern profiles count=$rejectedModern")
        }
        if (parsedBeans.isEmpty()) throw SubscriptionNoProfilesException()
        logSupportDiagnostics(groupId, parsedBeans.take(MAX_PROFILES_PER_GROUP))
        var index = 0
        val profiles = collectSubscriptionCandidates(parsedBeans, MAX_PROFILES_PER_GROUP) { bean ->
            if (ConfigBuilder.supportDecision(bean) !is BeanSupportDecision.Supported) {
                return@collectSubscriptionCandidates null
            }
            val idx = index++
            val profile = ProxyProfile(
                groupId = groupId,
                name = bean.name.ifBlank { "Server ${idx + 1}" },
                beanBlob = KryoSerializer.serialize(bean),
                protocolType = protocolTypeOf(bean),
                userOrder = idx,
            )
            ConfigBuilder.buildSingboxConfig(bean) to profile
        }.candidates
        if (profiles.isEmpty()) throw SubscriptionNoProfilesException()
        return profiles
    }

    private suspend fun retainStableIds(groupId: Long, profiles: List<ProxyProfile>): List<ProxyProfile> {
        val existingProfiles = profileDao.getAutoCandidatesByGroupId(groupId, MAX_PROFILES_PER_GROUP)
        val incomingBaseKeyCounts = profiles
            .groupingBy { it.stableBaseIdentityKey() }
            .eachCount()
        val existingByBaseIdentity = existingProfiles
            .groupBy { it.stableBaseIdentityKey() }
            .mapValues { (_, matches) -> matches.toMutableList() }
        val existingByFullIdentity = existingProfiles
            .groupBy { it.confirmationConfigOrNull() }
            .mapValues { (_, matches) -> matches.toMutableList() }
        return profiles.map { profile ->
            val baseKey = profile.stableBaseIdentityKey()
            val useFullKey = (incomingBaseKeyCounts[baseKey] ?: 0) > 1 ||
                ((existingByBaseIdentity[baseKey]?.size ?: 0) > 1)
            val matched = if (useFullKey) {
                existingByFullIdentity[profile.confirmationConfig()]?.removeFirstOrNull()
            } else {
                existingByBaseIdentity[baseKey]?.removeFirstOrNull()
            }
            if (matched != null) {
                profile.copy(
                    id = matched.id,
                    latencyMs = matched.latencyMs,
                    probeError = matched.probeError,
                    lastProbeAt = matched.lastProbeAt,
                )
            } else {
                profile
            }
        }
    }

    private suspend fun commitProfiles(
        groupId: Long,
        refreshGeneration: Long,
        profilesWithStableIds: List<ProxyProfile>,
        updatedGroup: SubscriptionGroup,
    ): Boolean {
        return if (database != null) {
            var didCommit = false
            database.withTransaction {
                val current = groupDao.getById(groupId)
                if (current?.refreshGeneration == refreshGeneration) {
                    profileDao.replaceSubscriptionProfiles(
                        groupId,
                        profilesWithStableIds,
                    )
                    didCommit = groupDao.commitRefresh(
                        id = groupId,
                        refreshGeneration = refreshGeneration,
                        lastUpdated = updatedGroup.lastUpdated,
                        lastAttemptAt = updatedGroup.lastAttemptAt,
                        lastRefreshErrorCode = updatedGroup.lastRefreshErrorCode,
                        lastServerCount = updatedGroup.lastServerCount,
                        bytesUsed = updatedGroup.bytesUsed,
                        bytesRemaining = updatedGroup.bytesRemaining,
                        expiryDate = updatedGroup.expiryDate,
                    ) == 1
                }
            }
            didCommit
        } else {
            if (groupDao.getById(groupId)?.refreshGeneration != refreshGeneration) {
                false
            } else {
                profileDao.replaceSubscriptionProfiles(
                    groupId,
                    profilesWithStableIds,
                )
                groupDao.commitRefresh(
                    id = groupId,
                    refreshGeneration = refreshGeneration,
                    lastUpdated = updatedGroup.lastUpdated,
                    lastAttemptAt = updatedGroup.lastAttemptAt,
                    lastRefreshErrorCode = updatedGroup.lastRefreshErrorCode,
                    lastServerCount = updatedGroup.lastServerCount,
                    bytesUsed = updatedGroup.bytesUsed,
                    bytesRemaining = updatedGroup.bytesRemaining,
                    expiryDate = updatedGroup.expiryDate,
                ) == 1
            }
        }
    }

    private suspend fun reconcileSelections(): Result<Unit> = try {
        reconcileCommittedSelections()
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "subscription selection reconciliation pending: ${e.javaClass.simpleName}")
        Result.failure(IOException("Subscription selection reconciliation pending", e))
    }

    private suspend fun beginRefresh(
        requested: SubscriptionGroup,
        scheduled: Boolean,
    ): SubscriptionGroup? {
        repeat(MAX_BEGIN_ATTEMPTS) {
            val current = groupDao.getById(requested.id) ?: return null
            val attemptAt = System.currentTimeMillis()
            if (scheduled && !current.shouldRunSingboxSubscriptionUpdate(attemptAt)) return null
            if (groupDao.tryBeginRefresh(current.id, current.refreshGeneration, attemptAt) == 1) {
                val source = if (scheduled) current else requested
                return source.copy(lastAttemptAt = attemptAt, refreshGeneration = current.refreshGeneration + 1)
            }
        }
        return null
    }

    private suspend fun recordRefreshFailure(
        groupId: Long,
        refreshGeneration: Long,
        lastAttemptAt: Long,
        failure: Throwable,
    ) {
        val errorCode = refreshErrorCode(failure)
        runCatching {
            val currentGroup = groupDao.getById(groupId)
            if (currentGroup?.refreshGeneration == refreshGeneration) {
                groupDao.commitRefresh(
                    id = groupId,
                    refreshGeneration = refreshGeneration,
                    lastUpdated = currentGroup.lastUpdated,
                    lastAttemptAt = lastAttemptAt,
                    lastRefreshErrorCode = errorCode,
                    lastServerCount = currentGroup.lastServerCount,
                    bytesUsed = currentGroup.bytesUsed,
                    bytesRemaining = currentGroup.bytesRemaining,
                    expiryDate = currentGroup.expiryDate,
                )
            }
        }.onFailure { statusFailure ->
            if (statusFailure !== failure) failure.addSuppressed(statusFailure)
        }
        Log.w(
            TAG,
            "refresh failed groupId=$groupId code=$errorCode " +
                "causes=${failure.safeCauseDiagnostics()}",
        )
    }

    private fun httpClientFor(group: SubscriptionGroup, allowInsecureRetry: Boolean): OkHttpClient = when {
        group.isBuiltin -> okHttpClient
        allowInsecureRetry -> insecureOkHttpClient
        else -> systemCaOkHttpClient
    }

    private suspend fun executeRequest(
        group: SubscriptionGroup,
        request: Request,
        allowInsecureRetry: Boolean,
    ): SubscriptionResponse {
        val client = httpClientFor(group, allowInsecureRetry)
        return try {
            executeCall(client, request)
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            if ((!group.isBuiltin && allowInsecureRetry) || !failure.canRetryViaLocalProxy()) throw failure
            val retryClient = fallbackClient(client) ?: throw failure
            Log.i(TAG, "refresh retry via local proxy groupId=${group.id}")
            executeCall(retryClient, request)
        }
    }

    private suspend fun executeCall(client: OkHttpClient, request: Request): SubscriptionResponse =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!continuation.isActive) {
                        response.close()
                        return
                    }
                    val result = runCatching {
                        response.use {
                            if (!it.isSuccessful) throw SubscriptionHttpException(it.code)
                            val userInfo = it.header("Subscription-Userinfo")
                            val expiry = SubscriptionInfoParser.parse(userInfo)?.expiryTimestamp ?: 0L
                            SubscriptionResponse(
                                code = it.code,
                                body = if (isSubscriptionExpired(expiry, System.currentTimeMillis())) {
                                    ""
                                } else {
                                    it.body?.readUtf8Limited(MAX_SUBSCRIPTION_BYTES) ?: ""
                                },
                                userInfo = userInfo,
                            )
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }

    private data class SubscriptionResponse(val code: Int, val body: String, val userInfo: String?)

    companion object {
        private const val TAG = "RawUpdater"
        const val PROTOCOL_VLESS = 0
        const val PROTOCOL_VMESS = 1
        const val PROTOCOL_TROJAN = 2
        const val PROTOCOL_SHADOWSOCKS = 3
        const val PROTOCOL_HYSTERIA2 = 4
        const val PROTOCOL_TUIC = 5
        const val PROTOCOL_ANYTLS = 6
        const val PROTOCOL_ENTERPRISE_VPN = 7
        const val PROTOCOL_LOCAL_PROXY = 8

        private const val USER_AGENT = "mihomo/1.19.23"
        private const val MAX_PROFILES_PER_GROUP = 2_000
        private const val MAX_SUBSCRIPTION_BYTES = 16L * 1024 * 1024
        private const val MAX_BEGIN_ATTEMPTS = 8

        private fun logSupportDiagnostics(groupId: Long, beans: List<AbstractBean>) {
            val decisions = beans.map { bean ->
                Triple(bean, 0L, ConfigBuilder.supportDecision(bean))
            }
            val supportedCount = decisions.count { it.third is BeanSupportDecision.Supported }
            val rejected = decisions.mapNotNull { (bean, profileId, decision) ->
                (decision as? BeanSupportDecision.Unsupported)?.let { RejectedBean(bean, profileId, it.error) }
            }
            Log.i(
                TAG,
                "subscription parsed groupId=$groupId parsed=${beans.size} supported=$supportedCount " +
                    "rejected=${rejected.size} byProtocol=${rejected.groupByProtocol()} " +
                    "byTransport=${rejected.groupByTransport()} byReason=${rejected.groupByReason()}",
            )
        }

        private data class RejectedBean(
            val bean: AbstractBean,
            val profileId: Long,
            val error: BeanSupportError,
        )

        private fun List<RejectedBean>.groupByProtocol(): String =
            groupingBy { it.bean.protocolLabel() }.eachCount().stableDiagnosticString()

        private fun List<RejectedBean>.groupByTransport(): String =
            groupBy {
                val standardBean = it.bean as? StandardV2RayBean
                val raw = standardBean
                    ?.rawTransportType
                    ?.ifBlank { standardBean.type }
                    .orEmpty()
                    .let(::subscriptionTransportDiagnosticLabel)
                val canonical = subscriptionTransportDiagnosticLabel(normalizeSingboxTransport(raw))
                "protocol=${it.bean.protocolLabel()} raw=$raw canonical=$canonical reason=${it.error.name}"
            }
                .toSortedMap()
                .entries
                .joinToString(prefix = "{", postfix = "}") { (key, values) ->
                    "$key count=${values.size} profileIds=${values.map { it.profileId }.filter { it != 0L }.take(3)}"
                }

        private fun List<RejectedBean>.groupByReason(): String =
            groupingBy { it.error.name }.eachCount().stableDiagnosticString()

        private fun Map<String, Int>.stableDiagnosticString(): String =
            entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { "${it.key}=${it.value}" }

        private fun normalizeError(e: Throwable): Throwable = when {
            e.isSubscriptionCertificateFailure() ->
                SSLHandshakeException("Subscription TLS certificate validation failed").initCause(e)
            else -> e
        }

        private fun refreshErrorCode(error: Throwable): String = when {
            error.isSubscriptionCertificateFailure() -> SubscriptionRefreshErrorCode.TLS_CERTIFICATE
            error.causeChain().any { it is SocketTimeoutException } -> SubscriptionRefreshErrorCode.TIMEOUT
            error.causeChain().any { it is UnknownHostException } -> SubscriptionRefreshErrorCode.DNS
            error.causeChain().any { it is SubscriptionHttpException } -> SubscriptionRefreshErrorCode.HTTP
            error.causeChain().any { it is SubscriptionNoProfilesException } ->
                SubscriptionRefreshErrorCode.NO_PROFILES
            error.causeChain().any { it is SubscriptionBodyTooLargeException } ->
                SubscriptionRefreshErrorCode.BODY_TOO_LARGE
            error.causeChain().any { it is IllegalArgumentException } -> SubscriptionRefreshErrorCode.INVALID_URL
            error.causeChain().any { it is IOException } -> SubscriptionRefreshErrorCode.NETWORK
            else -> SubscriptionRefreshErrorCode.UNKNOWN
        }

        private fun Throwable.safeCauseDiagnostics(): String {
            val causes = causeChain()
                .map { cause -> cause.safeCauseLabel() }
                .distinct()
                .joinToString(prefix = "[", postfix = "]")
            return "chain=$causes"
        }

        private fun Throwable.safeCauseLabel(): String {
            val text = message.orEmpty().lowercase()
            val flags = listOfNotNull(
                "expired".takeIf { text.contains("expired") || text.contains("not after") },
                "hostname_mismatch".takeIf { text.contains("hostname") || text.contains("peer not authenticated") },
                "trust_anchor".takeIf { text.contains("trust anchor") },
                "certificate_path_validation".takeIf {
                    this is CertPathValidatorException || text.contains("certpath") || text.contains("pkix")
                },
            )
            return if (flags.isEmpty()) {
                javaClass.simpleName
            } else {
                "${javaClass.simpleName}:${flags.joinToString(",")}"
            }
        }

        private fun Throwable.isSubscriptionCertificateFailure(): Boolean {
            if (this is SSLPeerUnverifiedException) return true
            if (this !is SSLHandshakeException) return false
            return causeChain().any { cause ->
                cause is CertificateException ||
                    cause is CertPathValidatorException ||
                    cause.message.orEmpty().containsCertificateFailureText()
            } ||
                message.orEmpty().containsCertificateFailureText()
        }

        private fun String.containsCertificateFailureText(): Boolean {
            val text = lowercase()
            return text.contains("chain validation failed") ||
                text.contains("trust anchor") ||
                text.contains("pkix") ||
                text.contains("certpath") ||
                text.contains("certificate")
        }

        fun protocolTypeOf(bean: ru.ozero.singboxfmt.AbstractBean): Int = when (bean) {
            is ru.ozero.singboxfmt.VLESSBean -> PROTOCOL_VLESS
            is VMessBean -> PROTOCOL_VMESS
            is TrojanBean -> PROTOCOL_TROJAN
            is ShadowsocksBean -> PROTOCOL_SHADOWSOCKS
            is ru.ozero.singboxfmt.Hysteria2Bean -> PROTOCOL_HYSTERIA2
            is ru.ozero.singboxfmt.TuicBean -> PROTOCOL_TUIC
            is ru.ozero.singboxfmt.AnyTlsBean -> PROTOCOL_ANYTLS
            is ru.ozero.singboxfmt.EnterpriseVpnBean -> PROTOCOL_ENTERPRISE_VPN
            is ru.ozero.singboxfmt.LocalProxyBean -> PROTOCOL_LOCAL_PROXY
            else -> PROTOCOL_VLESS
        }
    }
}

private fun IOException.canRetryViaLocalProxy(): Boolean = causeChain().none {
    it is SubscriptionHttpException ||
        it is SubscriptionBodyTooLargeException ||
        it is SSLException ||
        it is CertificateException ||
        it is CertPathValidatorException ||
        it is CancellationException
}

private fun Throwable.causeChain(): Sequence<Throwable> = generateSequence(this) { it.cause }

private fun ResponseBody.readUtf8Limited(maxBytes: Long): String {
    val declaredLength = contentLength()
    if (declaredLength > maxBytes) {
        throw SubscriptionBodyTooLargeException()
    }
    val out = ByteArrayOutputStream(minOf(maxBytes, 8_192L).toInt())
    byteStream().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read.toLong()
            if (total > maxBytes) {
                throw SubscriptionBodyTooLargeException()
            }
            out.write(buffer, 0, read)
        }
    }
    val charset = contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    return out.toString(charset.name())
}

fun isSupportedSubscriptionUrl(value: String): Boolean =
    value.trim().toHttpUrlOrNull()?.host?.isNotBlank() == true

object SubscriptionRefreshErrorCode {
    const val TLS_CERTIFICATE = "tls_certificate"
    const val TIMEOUT = "timeout"
    const val DNS = "dns"
    const val HTTP = "http"
    const val NO_PROFILES = "no_profiles"
    const val BODY_TOO_LARGE = "body_too_large"
    const val INVALID_URL = "invalid_url"
    const val NETWORK = "network"
    const val UNKNOWN = "unknown"
}

private class SubscriptionHttpException(val statusCode: Int) : IOException("Subscription HTTP $statusCode")

private class SubscriptionRefreshStaleException : IOException("Subscription refresh superseded")

private class SubscriptionNoProfilesException : IOException("Subscription contains no supported servers")

private class SubscriptionBodyTooLargeException : IOException("Subscription body too large")

fun isTransientSubscriptionRefreshFailure(error: Throwable): Boolean {
    val causes = generateSequence(error) { it.cause }.toList()
    if (
        causes.any {
            it is SubscriptionNoProfilesException ||
                it is SubscriptionBodyTooLargeException ||
                it is SubscriptionRefreshStaleException
        }
    ) {
        return false
    }
    val http = causes.filterIsInstance<SubscriptionHttpException>().firstOrNull()
    if (http != null) {
        return http.statusCode == 408 ||
            http.statusCode == 425 ||
            http.statusCode == 429 ||
            http.statusCode in 500..599
    }
    if (causes.any { it is SSLHandshakeException || it is SSLPeerUnverifiedException }) return false
    return causes.any { it is SocketTimeoutException || it is UnknownHostException || it is IOException }
}

private fun SubscriptionGroup.subscriptionTlsMode(allowInsecureRetry: Boolean): String = when {
    isBuiltin -> "system"
    allowInsecureRetry -> "insecure-retry"
    else -> "user-ca"
}

private fun ProxyProfile.stableBaseIdentityKey(): String =
    listOf(
        groupId.toString(),
        protocolType.toString(),
        recoveredIdentityBean()
            ?.let { "${it.serverAddress}|${it.serverPort}|${it.stableCredentialKey()}" }
            ?: beanBlob.contentHashCode().toString(),
    ).joinToString("|")

private fun ProxyProfile.stableFullIdentityKey(): String =
    listOf(
        stableBaseIdentityKey(),
        recoveredIdentityBean()
            ?.stableRuntimeKey()
            ?: "",
    ).joinToString("|")

private fun ProxyProfile.confirmationConfig(): String =
    ConfigBuilder.buildSingboxConfig(requireNotNull(recoveredIdentityBean()))

private fun ProxyProfile.confirmationConfigOrNull(): String? =
    runCatching { confirmationConfig() }.getOrNull()

private fun AbstractBean.stableCredentialKey(): String = when (this) {
    is VLESSBean -> "uuid=${uuid.trim()}"
    is VMessBean -> "uuid=${uuid.trim()}"
    is TrojanBean -> "password=${password.trim()}"
    is ShadowsocksBean -> "method=${method.trim()}|password=${password.trim()}"
    is ru.ozero.singboxfmt.TuicBean -> "uuid=$uuid|password=$password"
    is ru.ozero.singboxfmt.ModernTlsBean -> "password=$password"
    is StandardV2RayBean -> "uuid=${uuid.trim()}"
    else -> "blob=${listOf(serverAddress.trim(), serverPort, name.trim()).hashCode()}"
}

private fun ProxyProfile.recoveredIdentityBean(): AbstractBean? =
    PersistedProfileRecovery.recoverIdentity(beanBlob, protocolType)

private fun AbstractBean.stableRuntimeKey(): String = when (this) {
    is ru.ozero.singboxfmt.ModernTlsBean -> ru.ozero.singboxfmt.PortableProfileJson.encode(this)
        .getJSONObject("values").apply {
            remove("name")
            remove("serverAddress")
            remove("serverPort")
            remove("password")
            remove("uuid")
        }.toString()
    is VLESSBean -> listOf(
        standardV2RayRuntimeKey(),
        "flow=${flow.trim()}",
    ).joinToString("|")
    is VMessBean -> listOf(
        standardV2RayRuntimeKey(),
        "alterId=$alterId",
        "encryption=${encryption.trim()}",
    ).joinToString("|")
    is StandardV2RayBean -> standardV2RayRuntimeKey()
    is ShadowsocksBean -> listOf(
        "plugin=${plugin.trim()}",
        "pluginOpts=${pluginOpts.trim()}",
    ).joinToString("|")
    else -> ""
}

internal fun stableIdentityKeysForTest(bean: AbstractBean, groupId: Long = 1L): Pair<String, String> {
    val profile = ProxyProfile(
        groupId = groupId,
        name = bean.name,
        beanBlob = KryoSerializer.serialize(bean),
        protocolType = RawUpdater.protocolTypeOf(bean),
    )
    return profile.stableBaseIdentityKey() to profile.stableFullIdentityKey()
}

internal fun stableBeanKeysForTest(bean: AbstractBean): Pair<String, String> =
    bean.stableCredentialKey() to bean.stableRuntimeKey()

internal fun corruptedStableIdentityKeysForTest(blob: ByteArray, groupId: Long = 1L): Pair<String, String> {
    val profile = ProxyProfile(
        groupId = groupId,
        name = "corrupted",
        beanBlob = blob,
        protocolType = RawUpdater.PROTOCOL_VLESS,
    )
    return profile.stableBaseIdentityKey() to profile.stableFullIdentityKey()
}

private fun StandardV2RayBean.standardV2RayRuntimeKey(): String {
    val fields = listOf(
        "type=${type.trim()}",
        "security=${security.trim()}",
        "sni=${sni.trim()}",
        "host=${host.trim()}",
        "path=${path.trim()}",
        "grpcServiceName=${grpcServiceName.trim()}",
        "maxEarlyData=$maxEarlyData",
        "earlyDataHeaderName=${earlyDataHeaderName.trim()}",
        "splithttpMode=${splithttpMode.trim()}",
        "headerType=${headerType.trim()}",
        "mKcpSeed=${mKcpSeed.trim()}",
        "quicSecurity=${quicSecurity.trim()}",
        "quicKey=${quicKey.trim()}",
        "alpn=${alpn.trim()}",
        "allowInsecure=$allowInsecure",
        "utlsFingerprint=${utlsFingerprint.trim()}",
        "realityPublicKey=${realityPublicKey.trim()}",
        "realityShortId=${realityShortId.trim()}",
    )
    return if (type.trim().lowercase() in setOf("xhttp", "splithttp")) {
        (fields + "splithttpExtra=$splithttpExtra").joinToString("") { "${it.length}:$it" }
    } else {
        fields.joinToString("|")
    }
}

internal fun subscriptionTransportDiagnosticLabel(raw: String): String = when (val label = raw.trim().lowercase()) {
    "" -> "none"
    "tcp", "raw", "ws", "websocket", "http", "h2", "grpc", "httpupgrade",
    "splithttp", "xhttp", "quic", "kcp", "mkcp" -> label
    else -> "other"
}
