package ru.ozero.singboxsubscription.parser

import java.io.IOException
import java.net.URI
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

class CyberportalHttp(client: OkHttpClient, private val catalogUrl: String) {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    suspend fun get(uri: URI, ipv6Enabled: Boolean): String {
        require(uri.toString() == catalogUrl && ipv6Enabled)
        val request = Request.Builder().url(uri.toString()).build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (!it.isSuccessful) throw IOException("Catalog request failed")
                            val body = it.body ?: throw IOException("Catalog response is empty")
                            val source = body.source()
                            if (source.request(MAX_BYTES + 1)) throw IOException("Catalog response is too large")
                            source.readUtf8()
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }
    }

    private companion object {
        const val MAX_BYTES = 262144L
    }
}
