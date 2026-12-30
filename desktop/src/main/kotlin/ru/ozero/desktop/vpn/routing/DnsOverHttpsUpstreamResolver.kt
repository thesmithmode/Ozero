package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal class DnsOverHttpsUpstreamResolver(
    client: OkHttpClient? = null,
    private val endpoint: HttpUrl = DEFAULT_ENDPOINT,
    private val transactionId: () -> Int = { secureRandom.nextInt(1 shl 16) },
    socketFactory: SocketFactory? = null,
    ipv4Only: Boolean = false,
    callTimeoutMillis: Long = 6_000L,
) : AutoCloseable {
    private val ownsClient = client == null
    private val client = client ?: createPinnedClient(socketFactory, ipv4Only, callTimeoutMillis)

    override fun close() {
        if (!ownsClient) return
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
    }

    fun lookup(hostname: String): Array<InetAddress> = lookup(hostname, UpstreamDnsCancellation())

    internal fun lookupIpv4(hostname: String, cancellation: UpstreamDnsCancellation): Array<InetAddress> =
        queryAddress(hostname, DnsMessage.A_TYPE, cancellation).toTypedArray()

    internal fun lookup(hostname: String, cancellation: UpstreamDnsCancellation): Array<InetAddress> {
        val queryTypes: List<Int> = listOf(DnsMessage.A_TYPE, DnsMessage.AAAA_TYPE)
        val addresses: List<InetAddress> = queryTypes.flatMap { type: Int ->
            queryAddress(hostname, type, cancellation)
        }
        return addresses.distinctBy { address: InetAddress -> address.hostAddress }.toTypedArray()
    }

    /** OkHttp DNS adapter that preserves fail-closed behavior and never consults system DNS. */
    fun asOkHttpDns(
        ipv6Enabled: Boolean = true,
        cancellation: UpstreamDnsCancellation = UpstreamDnsCancellation(),
    ): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            try {
                return (
                    if (ipv6Enabled) {
                        this@DnsOverHttpsUpstreamResolver.lookup(hostname, cancellation)
                    } else {
                        this@DnsOverHttpsUpstreamResolver.lookupIpv4(hostname, cancellation)
                    }
                    )
                    .toList()
                    .takeIf { it.isNotEmpty() }
                    ?: throw UnknownHostException("Secure upstream DNS returned no addresses")
            } catch (failure: UnknownHostException) {
                throw failure
            } catch (failure: Exception) {
                throw UnknownHostException("Secure upstream DNS lookup failed").apply {
                    initCause(failure)
                }
            }
        }
    }

    private fun queryAddress(hostname: String, type: Int, cancellation: UpstreamDnsCancellation): List<InetAddress> {
        check(!Thread.currentThread().isInterrupted) { "Secure upstream DNS lookup was cancelled" }
        val requestBytes = DnsMessage.query(hostname, type, transactionId())
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", DNS_MEDIA_TYPE.toString())
            .post(requestBytes.toRequestBody(DNS_MEDIA_TYPE))
            .build()
        val call = client.newCall(request)
        val cancelCall: () -> Unit = call::cancel
        cancellation.register(cancelCall)
        try {
            if (Thread.currentThread().isInterrupted) cancellation.cancel()
            val responseBytes = call.execute().use { response ->
                require(response.code == 200) { "Secure upstream DNS returned an unsuccessful HTTP status" }
                val body = response.body ?: throw IOException("Secure upstream DNS response has no body")
                val mediaType = body.contentType()
                require(mediaType?.type == "application" && mediaType.subtype == "dns-message") {
                    "Secure upstream DNS returned an unexpected media type"
                }
                val contentLength = body.contentLength()
                require(contentLength == -1L || contentLength <= MAX_RESPONSE_BYTES) {
                    "Secure upstream DNS response exceeds the size limit"
                }
                readBounded(body.byteStream())
            }
            return DnsMessage.addresses(responseBytes, hostname, type, DnsMessage.id(requestBytes))
        } finally {
            cancellation.unregister(cancelCall)
        }
    }

    companion object {
        private const val DNS_MEDIA_TYPE_VALUE = "application/dns-message"
        internal const val MAX_RESPONSE_BYTES = 4096
        private const val CONNECT_TIMEOUT_MILLIS = 2500L
        private const val READ_TIMEOUT_MILLIS = 2500L
        private const val CALL_TIMEOUT_MILLIS = 6000L
        private const val DOH_HOSTNAME = "cloudflare-dns.com"
        private val DNS_MEDIA_TYPE = DNS_MEDIA_TYPE_VALUE.toMediaType()
        private val DEFAULT_ENDPOINT = "https://$DOH_HOSTNAME/dns-query".toHttpUrl()
        private val secureRandom = SecureRandom()
        private val bootstrapAddresses = listOf(
            byteArrayOf(1, 1, 1, 1),
            byteArrayOf(1, 0, 0, 1),
            byteArrayOf(
                0x26, 0x06, 0x47, 0x00, 0x47, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x11, 0x11,
            ),
            byteArrayOf(
                0x26, 0x06, 0x47, 0x00, 0x47, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x01,
            ),
        )

        internal fun createPinnedClient(
            socketFactory: SocketFactory? = null,
            ipv4Only: Boolean = false,
            callTimeoutMillis: Long = CALL_TIMEOUT_MILLIS,
        ): OkHttpClient {
            return OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        if (!hostname.equals(DOH_HOSTNAME, ignoreCase = true)) {
                            throw UnknownHostException("Unexpected secure DNS bootstrap host")
                        }
                        return bootstrapAddresses.filter { !ipv4Only || it.size == 4 }
                            .map { InetAddress.getByAddress(DOH_HOSTNAME, it) }
                    }
                })
                .connectTimeout(CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                .readTimeout(READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                .callTimeout(callTimeoutMillis, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                // DNS POSTs are read-only; retry only the already pinned routes within the same call deadline.
                .retryOnConnectionFailure(true)
                .apply {
                    if (socketFactory != null) this.socketFactory(socketFactory)
                }
                .build()
        }

        private fun readBounded(input: java.io.InputStream): ByteArray {
            input.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= MAX_RESPONSE_BYTES) {
                        "Secure upstream DNS response exceeds the size limit"
                    }
                    output.write(buffer, 0, count)
                }
                return output.toByteArray()
            }
        }
    }
}

/** A cancellation scope used by one upstream route-resolution batch. */
internal class UpstreamDnsCancellation {
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val actions = java.util.concurrent.ConcurrentHashMap.newKeySet<() -> Unit>()

    fun register(action: () -> Unit) {
        if (cancelled.get()) {
            action()
            return
        }
        actions += action
        if (cancelled.get() && actions.remove(action)) action()
    }

    fun unregister(action: () -> Unit) {
        actions -= action
    }

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        actions.forEach { action ->
            if (actions.remove(action)) runCatching(action)
        }
    }
}

internal object DnsMessage {
    fun query(hostname: String, type: Int, id: Int): ByteArray {
        require(type == 1 || type == 28)
        require(id in 0..0xffff)
        val name = hostname.removeSuffix(".")
        require(RoutingHostname.isValidAscii(name)) { "Upstream hostname must be a normalized DNS name" }
        val question = ByteArrayOutputStream()
        name.lowercase(Locale.ROOT).split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            question.write(bytes.size)
            question.write(bytes)
        }
        question.write(0)
        question.write(type ushr 8)
        question.write(type)
        question.write(0)
        question.write(1)
        val encodedQuestion = question.toByteArray()
        val header = byteArrayOf(
            (id ushr 8).toByte(), id.toByte(),
            1, 0,
            0, 1,
            0, 0,
            0, 0,
            0, 0,
        )
        return header + encodedQuestion
    }

    fun addresses(packet: ByteArray, expectedHostname: String, expectedType: Int, expectedId: Int): List<InetAddress> {
        require(packet.size in DNS_HEADER_SIZE..DnsOverHttpsUpstreamResolver.MAX_RESPONSE_BYTES) {
            "Secure upstream DNS response has an invalid size"
        }
        val reader = Reader(packet)
        val (answerCount, totalRecords) = recordCounts(reader, expectedId)

        var offset = DNS_HEADER_SIZE
        val questionName = reader.name(offset)
        offset = questionName.nextOffset
        val questionType = reader.u16(offset)
        val questionClass = reader.u16(offset + 2)
        offset += 4
        require(
            questionName.value == normalizeName(expectedHostname) &&
                questionType == expectedType &&
                questionClass == CLASS_IN
        ) {
            "Secure upstream DNS response question does not match the query"
        }

        val aliases = mutableMapOf<String, MutableSet<String>>()
        val addresses = mutableListOf<AddressRecord>()
        repeat(totalRecords) { index ->
            val owner = reader.name(offset)
            offset = owner.nextOffset
            val type = reader.u16(offset)
            val recordClass = reader.u16(offset + 2)
            val dataLength = reader.u16(offset + 8)
            val dataOffset = offset + 10
            val dataEnd = dataOffset + dataLength
            require(dataEnd <= packet.size) { "Secure upstream DNS response contains a truncated record" }
            if (index < answerCount) {
                when (type) {
                    A_TYPE, AAAA_TYPE -> {
                        val expectedBytes = if (type == A_TYPE) 4 else 16
                        require(dataLength == expectedBytes) {
                            "Secure upstream DNS returned an invalid address length"
                        }
                        if (recordClass == CLASS_IN) {
                            addresses += AddressRecord(owner.value, type, packet.copyOfRange(dataOffset, dataEnd))
                        }
                    }
                    CNAME_TYPE -> {
                        val target = reader.name(dataOffset)
                        require(target.nextOffset == dataEnd) { "Secure upstream DNS returned an invalid alias record" }
                        if (recordClass == CLASS_IN) aliases.getOrPut(owner.value) { mutableSetOf() }.add(target.value)
                    }
                }
            }
            offset = dataEnd
        }
        require(offset == packet.size) { "Secure upstream DNS response has trailing data" }

        val current = resolveAlias(questionName.value, aliases, addresses)

        return addresses.asSequence()
            .filter { it.type == expectedType && it.owner == current }
            .map { record ->
                val address = InetAddress.getByAddress(expectedHostname, record.bytes)
                require(address.address.size == record.bytes.size) {
                    "Secure upstream DNS returned an invalid address family"
                }
                address
            }
            .distinctBy { it.hostAddress }
            .toList()
    }

    private fun recordCounts(reader: Reader, expectedId: Int): Pair<Int, Int> {
        val id = reader.u16(0)
        val flags = reader.u16(2)
        require(
            id == expectedId &&
                (flags and QR_FLAG) != 0 &&
                (flags and OPCODE_MASK) == 0 &&
                (flags and TRUNCATED_FLAG) == 0
        ) { "Secure upstream DNS response does not match the query" }
        require((flags and RCODE_MASK) == 0) { "Secure upstream DNS returned a DNS error" }
        val questionCount = reader.u16(4)
        val answerCount = reader.u16(6)
        val authorityCount = reader.u16(8)
        val additionalCount = reader.u16(10)
        require(questionCount == 1 && answerCount + authorityCount + additionalCount <= MAX_RECORDS) {
            "Secure upstream DNS response has an invalid record count"
        }

        return answerCount to (answerCount + authorityCount + additionalCount)
    }

    private fun resolveAlias(
        questionName: String,
        aliases: Map<String, Set<String>>,
        addresses: List<AddressRecord>,
    ): String {
        var current = questionName
        val visited = mutableSetOf(current)
        while (true) {
            val targets = aliases[current] ?: break
            require(targets.size == 1 && addresses.none { it.owner == current }) {
                "Secure upstream DNS returned ambiguous alias records"
            }
            current = targets.single()
            require(current.isNotEmpty() && visited.size <= MAX_CNAME_DEPTH && visited.add(current)) {
                "Secure upstream DNS returned an invalid or excessive alias chain"
            }
        }

        return current
    }

    private fun normalizeName(name: String): String = name.removeSuffix(".").lowercase(Locale.ROOT)

    private data class AddressRecord(val owner: String, val type: Int, val bytes: ByteArray)

    private class Reader(private val packet: ByteArray) {
        fun u16(offset: Int): Int {
            require(offset >= 0 && offset + 2 <= packet.size) {
                "Secure upstream DNS response is truncated"
            }
            return ((packet[offset].toInt() and 0xff) shl 8) or (packet[offset + 1].toInt() and 0xff)
        }

        fun name(startOffset: Int): ParsedName {
            var offset = startOffset
            var nextOffset: Int? = null
            var jumps = 0
            val labels = mutableListOf<String>()
            val visited = mutableSetOf<Int>()
            while (true) {
                require(offset < packet.size) { "Secure upstream DNS response contains a truncated name" }
                val length = packet[offset].toInt() and 0xff
                when {
                    length == 0 -> {
                        if (nextOffset == null) nextOffset = offset + 1
                        break
                    }
                    (length and POINTER_MASK) == POINTER_MASK -> {
                        require(offset + 1 < packet.size) {
                            "Secure upstream DNS response contains a truncated pointer"
                        }
                        val pointer = ((length and POINTER_VALUE_MASK) shl 8) or (packet[offset + 1].toInt() and 0xff)
                        require(pointer < packet.size && visited.add(pointer) && jumps++ < MAX_NAME_POINTERS) {
                            "Secure upstream DNS response contains an invalid name pointer"
                        }
                        if (nextOffset == null) nextOffset = offset + 2
                        offset = pointer
                    }
                    (length and LABEL_TAG_MASK) == 0 -> {
                        require(length <= MAX_LABEL_BYTES && offset + 1 + length <= packet.size) {
                            "Secure upstream DNS response contains an invalid label"
                        }
                        val labelBytes = packet.copyOfRange(offset + 1, offset + 1 + length)
                        require(labelBytes.all { (it.toInt() and 0xff) in 0x21..0x7e && it != '.'.code.toByte() }) {
                            "Secure upstream DNS response contains a malformed hostname label"
                        }
                        labels += labelBytes.toString(Charsets.US_ASCII).lowercase(Locale.ROOT)
                        offset += 1 + length
                    }
                    else -> throw IllegalArgumentException(
                        "Secure upstream DNS response uses an unsupported label type",
                    )
                }
            }
            require(labels.sumOf(String::length) + labels.size - 1 <= RoutingHostname.MAX_LENGTH) {
                "Secure upstream DNS response name is too long"
            }
            return ParsedName(labels.joinToString("."), nextOffset ?: offset)
        }
    }

    private data class ParsedName(val value: String, val nextOffset: Int)

    fun id(bytes: ByteArray): Int = ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)

    private const val DNS_HEADER_SIZE = 12
    private const val MAX_RECORDS = 256
    private const val MAX_CNAME_DEPTH = 8
    private const val MAX_NAME_POINTERS = 32
    private const val MAX_LABEL_BYTES = 63
    private const val QR_FLAG = 0x8000
    private const val OPCODE_MASK = 0x7800
    private const val TRUNCATED_FLAG = 0x0200
    private const val RCODE_MASK = 0x000f
    private const val POINTER_MASK = 0xc0
    private const val POINTER_VALUE_MASK = 0x3f
    private const val LABEL_TAG_MASK = 0xc0
    private const val CLASS_IN = 1
    internal const val A_TYPE = 1
    private const val CNAME_TYPE = 5
    internal const val AAAA_TYPE = 28
}
