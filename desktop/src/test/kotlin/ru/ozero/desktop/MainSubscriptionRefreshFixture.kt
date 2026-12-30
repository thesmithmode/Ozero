package ru.ozero.desktop

import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeEach
import ru.ozero.desktop.settings.DesktopSubscriptionClient

internal abstract class MainSubscriptionRefreshFixture : MainDesktopActionFixture() {
    protected val source = cachedSource("Source").let { it.copy(profiles = it.profiles.take(1), serverCount = 1) }
    protected val other = cachedSource("Other", 1).let { it.copy(profiles = it.profiles.take(1), serverCount = 1) }
    protected val requests = CopyOnWriteArrayList<String>()
    protected val requestCacheControls = CopyOnWriteArrayList<String>()
    protected val calls = CopyOnWriteArrayList<Call>()
    protected val insecureRequests = CopyOnWriteArrayList<String>()
    private lateinit var offline: DesktopSubscriptionClient

    protected var requestEntered = CountDownLatch(1)

    @Volatile
    protected var responseBody = ByteArray(0)

    @Volatile
    protected var releaseResponse: CountDownLatch? = null

    override fun createSubscriptionClient() = offline

    @BeforeEach
    fun installOfflineClient() {
        val link = "vless://00000000-0000-4000-8000-000000000000@fresh.example:443?" +
            "encryption=none&security=tls&sni=fresh.example#Replacement"
        responseBody = Base64.getEncoder().encode(link.toByteArray())
        fun transport(insecure: Boolean) = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url.toString()
            requestCacheControls += request.header("Cache-Control").orEmpty()
            if (insecure) insecureRequests += request.url.toString()
            val gate = releaseResponse
            calls += chain.call()
            requestEntered.countDown()
            check(gate?.await(10, TimeUnit.SECONDS) != false)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(if (request.url.encodedPath == "/fail") 503 else 200)
                .message("Offline")
                .body(
                    when (request.url.encodedPath) {
                        "/malformed" -> "not a subscription".toByteArray()
                        "/large" -> ByteArray(8 * 1024 * 1024 + 1) { 'x'.code.toByte() }
                        else -> responseBody
                    }.toResponseBody(),
                )
                .build()
        }.build()
        offline = DesktopSubscriptionClient(transport(false), transport(true))
        assertSame(offline, desktop.subscriptionClient)
        desktop.subscriptionGroups = listOf(source, other)
        desktop.subscriptionStore.save(desktop.subscriptionGroups)
    }
}
