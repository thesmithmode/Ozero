package ru.ozero.singboxsubscription

import android.util.Log
import androidx.room.withTransaction
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.SubscriptionDownloadRoute
import ru.ozero.singboxfmt.SubscriptionRoutePolicy
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxfmt.isSubscriptionConfirmationAccepted
import ru.ozero.singboxfmt.isSubscriptionExpired
import ru.ozero.singboxfmt.requiresSubscriptionConfirmation
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.parser.SubscriptionInfoParser

typealias SubscriptionProxySession = (OkHttpClient) -> OkHttpClient?

class RawUpdater(
    private val okHttpClient: OkHttpClient,
    private val groupDao: SubscriptionGroupDao,
    private val profileDao: ProxyProfileDao,
    private val systemCaOkHttpClient: OkHttpClient = okHttpClient,
    private val insecureOkHttpClient: OkHttpClient = okHttpClient,
    private val database: SingboxDatabase? = null,
    private val reconcileCommittedSelections: suspend () -> Unit = {},
    private val proxySession: () -> SubscriptionProxySession = { { null } },
    private val pinnedProfileId: suspend () -> Long? = { null },
    private val directAllowed: () -> Boolean = { true },
    private val withPinnedProfile: suspend (suspend (Long?) -> Unit) -> Unit = { block ->
        block(pinnedProfileId())
    },
) {
    private val refreshLocks = SubscriptionRefreshCoordinator()
    private val profilePreparation = SubscriptionProfilePreparation(profileDao) { rejectedModern ->
        Log.w(TAG, "subscription rejected unsupported modern profiles count=$rejectedModern")
    }

    suspend fun refresh(group: SubscriptionGroup, allowInsecureRetry: Boolean = false): Result<Int> =
        refreshLocked(group, allowInsecureRetry, scheduled = false)

    suspend fun refreshIfDue(group: SubscriptionGroup): Result<Int> =
        refreshLocked(group, allowInsecureRetry = false, scheduled = true)

    private suspend fun refreshLocked(
        requested: SubscriptionGroup,
        allowInsecureRetry: Boolean,
        scheduled: Boolean,
    ): Result<Int> = refreshLocks.refresh(
        requested, scheduled, allowInsecureRetry,
        current = { groupDao.getById(requested.id) },
    ) { effective, waited ->
        withContext(Dispatchers.IO) {
            val error = reconcileSelections().exceptionOrNull()
            if (error != null) {
                SubscriptionRefreshCoordinator.Outcome(Result.failure(error), null)
            } else {
                val group = beginRefresh(effective, scheduled, waited, allowInsecureRetry)
                val result = when {
                    group != null -> downloadAndCommit(group, allowInsecureRetry)
                    scheduled -> Result.success(0)
                    else -> Result.failure(SubscriptionRefreshStaleException())
                }
                SubscriptionRefreshCoordinator.Outcome(result, group)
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
            val route = downloadRoute(group, allowInsecureRetry)
            val first = executeRequest(route, request)
            Log.i(
                TAG,
                "refresh response groupId=${group.id} generation=$refreshGeneration " +
                    "http=${first.code} bodyChars=${first.body.length}",
            )
            val snapshot = confirmSnapshot(group, request, route, first)
            val updatedGroup = updatedGroup(group, snapshot.response)
            val count = commitSnapshot(group.id, refreshGeneration, snapshot, updatedGroup)
            if (count == null) {
                Log.i(TAG, "refresh superseded groupId=${group.id} generation=$refreshGeneration")
                return@runCatching 0
            }
            committedRefresh = true
            Log.i(
                TAG,
                "refresh committed groupId=${group.id} generation=$refreshGeneration " +
                    "servers=$count",
            )
            count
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

    private suspend fun updatedGroup(group: SubscriptionGroup, response: SubscriptionResponse): SubscriptionGroup {
        val info = SubscriptionInfoParser.parseQuota(response.userInfo)
        val current = groupDao.getById(group.id) ?: group
        val usedBytes = info?.let { it.uploadBytes + minOf(it.downloadBytes, Long.MAX_VALUE - it.uploadBytes) }
            ?: current.bytesUsed
        return current.copy(
            lastUpdated = System.currentTimeMillis(),
            lastAttemptAt = group.lastAttemptAt,
            lastRefreshErrorCode = null,
            bytesUsed = usedBytes,
            bytesRemaining = info?.let { maxOf(0L, it.totalBytes - usedBytes) } ?: current.bytesRemaining,
            expiryDate = info?.expiryTimestamp ?: current.expiryDate,
        )
    }

    private suspend fun commitSnapshot(
        groupId: Long,
        generation: Long,
        snapshot: ConfirmedSnapshot,
        updatedGroup: SubscriptionGroup,
    ): Int? {
        for (attempt in 0 until 3) {
            val referenced = if (attempt == 0) snapshot.references else referencedProfiles(groupId, pinnedProfileId())
            val expiry = SubscriptionInfoParser.parse(snapshot.response.userInfo)?.expiryTimestamp ?: 0L
            val profiles = if (isSubscriptionExpired(expiry, System.currentTimeMillis())) {
                emptyList()
            } else if (attempt == 0) {
                snapshot.profiles
            } else {
                profilePreparation.retainStableIds(
                    groupId,
                    profilePreparation.parseProfiles(groupId, snapshot.response.body, referenced),
                    referenced,
                )
            }
            when (commitProfiles(groupId, generation, profiles, updatedGroup, referenced.map { it.id }.toSet())) {
                CommitResult.COMMITTED -> return profiles.size
                CommitResult.SUPERSEDED -> return null
                CommitResult.RETRY -> Unit
            }
        }
        throw IOException("Subscription references changed during refresh")
    }

    private data class ConfirmedSnapshot(
        val response: SubscriptionResponse,
        val profiles: List<ProxyProfile>,
        val references: List<ProxyProfile>,
    )

    private suspend fun confirmSnapshot(
        group: SubscriptionGroup,
        request: Request,
        route: SubscriptionDownloadRoute<OkHttpClient>,
        first: SubscriptionResponse,
    ): ConfirmedSnapshot {
        val referenced = referencedProfiles(group.id, pinnedProfileId())
        val firstExpiry = SubscriptionInfoParser.parse(first.userInfo)?.expiryTimestamp ?: 0L
        if (isSubscriptionExpired(firstExpiry, System.currentTimeMillis())) {
            return ConfirmedSnapshot(first, emptyList(), referenced)
        }
        val profiles = profilePreparation.retainStableIds(
            group.id,
            profilePreparation.parseProfiles(group.id, first.body, referenced),
            referenced,
        )
        val history = groupDao.getById(group.id)
        if (history == null || history.subscriptionUrl != group.subscriptionUrl) {
            return ConfirmedSnapshot(first, profiles, referenced)
        }
        val previous = profileDao.getByGroupIdLimited(group.id, MAX_PROFILES_PER_GROUP)
        val suspicious = requiresSubscriptionConfirmation(
            previous.map { it.id },
            profiles.map { it.id },
            false,
            false,
        )
        if (!suspicious) return ConfirmedSnapshot(first, profiles, referenced)
        val requestAgain = request.newBuilder().header("Cache-Control", "no-cache").build()
        val second = executeRequest(route, requestAgain)
        val confirmedExpiry = SubscriptionInfoParser.parse(second.userInfo)?.expiryTimestamp ?: 0L
        if (isSubscriptionExpired(confirmedExpiry, System.currentTimeMillis())) {
            return ConfirmedSnapshot(second, emptyList(), referenced)
        }
        val confirmed = profilePreparation.parseProfiles(group.id, second.body, referenced)
        if (!isSubscriptionConfirmationAccepted(
                profiles.map { it.confirmationConfig() },
                confirmed.map { it.confirmationConfig() },
                false,
                isSubscriptionExpired(confirmedExpiry, System.currentTimeMillis()),
            )
        ) {
            throw IOException("Subscription confirmation did not match")
        }
        return ConfirmedSnapshot(
            second,
            profilePreparation.retainStableIds(group.id, confirmed, referenced),
            referenced,
        )
    }

    private suspend fun referencedProfiles(groupId: Long, pin: Long?): List<ProxyProfile> =
        profileDao.getChainMembersForRefresh(groupId)
            .plus(listOfNotNull(pin?.let { profileDao.getById(it) }?.takeIf { it.groupId == groupId }))
            .distinctBy { it.id }

    private enum class CommitResult { COMMITTED, SUPERSEDED, RETRY }

    private suspend fun commitProfiles(
        groupId: Long,
        refreshGeneration: Long,
        profilesWithStableIds: List<ProxyProfile>,
        updatedGroup: SubscriptionGroup,
        expectedReferences: Set<Long>,
    ): CommitResult {
        var result = CommitResult.SUPERSEDED
        withPinnedProfile { pin ->
            suspend fun commit() {
                if (groupDao.getById(groupId)?.refreshGeneration != refreshGeneration) return
                if (referencedProfiles(groupId, pin).map { it.id }.toSet() != expectedReferences) {
                    result = CommitResult.RETRY
                    return
                }
                profileDao.replaceSubscriptionProfiles(groupId, profilesWithStableIds)
                result = if (groupDao.commitRefresh(
                        id = groupId,
                        refreshGeneration = refreshGeneration,
                        lastUpdated = updatedGroup.lastUpdated,
                        lastAttemptAt = updatedGroup.lastAttemptAt,
                        lastRefreshErrorCode = updatedGroup.lastRefreshErrorCode,
                        lastServerCount = profilesWithStableIds.size,
                        bytesUsed = updatedGroup.bytesUsed,
                        bytesRemaining = updatedGroup.bytesRemaining,
                        expiryDate = updatedGroup.expiryDate,
                    ) == 1
                ) {
                    CommitResult.COMMITTED
                } else {
                    CommitResult.SUPERSEDED
                }
            }
            if (database != null) database.withTransaction { commit() } else commit()
        }
        return result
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
        waited: Boolean,
        allowInsecureRetry: Boolean,
    ): SubscriptionGroup? {
        repeat(MAX_BEGIN_ATTEMPTS) {
            val current = groupDao.getById(requested.id) ?: return null
            if (allowInsecureRetry && !current.sameRefreshSource(requested)) return null
            val attemptAt = System.currentTimeMillis()
            if (scheduled && !current.shouldRunSingboxSubscriptionUpdate(attemptAt)) return null
            if (groupDao.tryBeginRefresh(current.id, current.refreshGeneration, attemptAt) == 1) {
                val recheckSource = waited || allowInsecureRetry
                val checked = if (recheckSource) groupDao.getById(current.id) ?: return null else current
                if (recheckSource &&
                    (!checked.sameRefreshSource(current) || checked.refreshGeneration != current.refreshGeneration + 1)
                ) {
                    return@repeat
                }
                // The claimed generation and download source must come from the same stored state.
                return checked.copy(lastAttemptAt = attemptAt, refreshGeneration = current.refreshGeneration + 1)
            }
        }
        return null
    }

    private fun SubscriptionGroup.sameRefreshSource(other: SubscriptionGroup): Boolean =
        id == other.id &&
            subscriptionUrl == other.subscriptionUrl &&
            isBuiltin == other.isBuiltin &&
            allowInsecureTls == other.allowInsecureTls &&
            updateWhenConnectedOnly == other.updateWhenConnectedOnly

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

    private fun downloadRoute(group: SubscriptionGroup, allowInsecureRetry: Boolean) = SubscriptionDownloadRoute(
        direct = httpClientFor(group, allowInsecureRetry),
        policy = {
            if (group.updateWhenConnectedOnly || !directAllowed()) {
                SubscriptionRoutePolicy.PROXY_ONLY
            } else {
                SubscriptionRoutePolicy.DIRECT_THEN_PROXY
            }
        },
        verifiedTls = !group.allowInsecureTls && !allowInsecureRetry,
        activeProxy = proxySession(),
        responseFailure = { it is SubscriptionHttpException || it is SubscriptionBodyTooLargeException },
    )

    private suspend fun executeRequest(
        route: SubscriptionDownloadRoute<OkHttpClient>,
        request: Request,
    ): SubscriptionResponse {
        currentCoroutineContext().ensureActive()
        val client = route.initial()
        return try {
            executeCall(client, request)
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            executeCall(route.retry(failure), request)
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
        private const val MAX_SUBSCRIPTION_BYTES = 16L * 1024 * 1024
        private const val MAX_BEGIN_ATTEMPTS = 8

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

private class SubscriptionHttpException(val statusCode: Int) : IOException("Subscription HTTP $statusCode")

private class SubscriptionRefreshStaleException : IOException("Subscription refresh superseded")

internal class SubscriptionNoProfilesException : IOException("Subscription contains no supported servers")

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
