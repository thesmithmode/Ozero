package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Pointer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

internal data class UrnetworkDesktopSharedTraffic(val unpaidBytes: Long, val stale: Boolean)

/**
 * Read the same account transfer statistic as Android's wallet controller, directly
 * from the existing authorized device API. No payment/wallet fetch or sharing setting.
 * Calls never block the desktop session and at most one request can be outstanding.
 */
internal class UrnetworkDesktopSharedTrafficReader(
    private val nativeApi: UrnetworkNativeApi,
    private val device: Long,
    private val clockNanos: () -> Long = System::nanoTime,
) : AutoCloseable {
    private var api = 0L
    private var request: Request? = null
    private var lastRequest: Long? = null
    private var sample: Sample? = null
    private var failed = false
    private var closing = false

    fun read(): Pair<UrnetworkServiceLoad, UrnetworkDesktopSharedTraffic?> {
        if (closing) return UrnetworkServiceLoad.ERROR to null
        val now = clockNanos()
        collect(now)
        val sinceRequest = lastRequest?.let { now - it } ?: Long.MAX_VALUE
        if (request == null && sinceRequest >= POLL_NANOS) {
            request(now)
        }
        val current = sample
        return if (current == null) {
            (if (failed) UrnetworkServiceLoad.ERROR else UrnetworkServiceLoad.LOADING) to null
        } else {
            UrnetworkServiceLoad.READY to UrnetworkDesktopSharedTraffic(
                current.bytes, failed || now - current.observed >= STALE_NANOS,
            )
        }
    }

    private fun collect(now: Long) {
        val pending = request ?: return
        val reply = pending.reply.getNow(null)
        if (reply == null) {
            // A late native result remains safe. Do not queue unlimited requests
            // merely because the provider's HTTP request hasn't replied yet.
            if (now - pending.started >= TIMEOUT_NANOS) failed = true
            return
        }
        PENDING.remove(pending.token)
        request = null
        val bytes = runCatching {
            check(reply.error == null)
            parseUrnetworkUnpaidBytes(requireNotNull(reply.json))
        }.getOrNull()
        failed = bytes == null
        if (bytes != null) sample = Sample(bytes, now)
    }

    private fun request(now: Long) {
        lastRequest = now
        val pending = Request(NEXT_TOKEN.incrementAndGet(), now, CompletableFuture())
        runCatching {
            if (api == 0L) {
                api = nativeApi.urnet_device_get_api(device)
                check(api != 0L)
            }
            PENDING[pending.token] = pending.reply
            request = pending
            nativeApi.urnet_api_get_transfer_stats(api, CALLBACK, Pointer.createConstant(pending.token))
        }.onFailure {
            PENDING.remove(pending.token)
            request = null
            failed = true
        }
    }

    override fun close() {
        closing = true
        request?.let { PENDING.remove(it.token) }
        request = null
        if (api != 0L) {
            // Device owns its actual API. Only release the acquired reference.
            check(nativeApi.urnet_release(api) != 0.toByte()) { "URnetwork transfer statistics handle release failed" }
            api = 0L
        }
    }

    private data class Request(val token: Long, val started: Long, val reply: CompletableFuture<Reply>)
    private data class Reply(val json: String?, val error: String?)
    private data class Sample(val bytes: Long, val observed: Long)

    private companion object {
        val POLL_NANOS = TimeUnit.SECONDS.toNanos(30)
        val TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15)
        val STALE_NANOS = TimeUnit.MINUTES.toNanos(2)
        val NEXT_TOKEN = AtomicLong(0x1_0000_0000L)
        val PENDING = ConcurrentHashMap<Long, CompletableFuture<Reply>>()

        // A native callback may arrive after Stop; the JNA trampoline lives for
        // the process and a removed opaque token cannot update another session.
        val CALLBACK = UrnetworkNativeApi.TransferStatsCallback { context, json, error ->
            PENDING[Pointer.nativeValue(context)]?.complete(Reply(json, error))
        }
    }
}

internal fun parseUrnetworkUnpaidBytes(raw: String): Long {
    require(raw.length <= 16 * 1024) { "URnetwork transfer result exceeds its size limit" }
    val value = JSONObject(raw).opt("unpaid_bytes_provided")
    require(value is Int || value is Long) { "URnetwork shared traffic count is missing or invalid" }
    return (value as Number).toLong().also { require(it >= 0) }
}
