package ru.ozero.singboxsubscription

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.singboxroom.entity.SubscriptionGroup

abstract class RawUpdaterTestFixture {
    protected val server = MockWebServer()
    protected lateinit var groupDao: FakeSubscriptionGroupDao
    protected lateinit var profileDao: FakeProxyProfileDao
    protected lateinit var rawUpdater: RawUpdater

    protected val vless1 =
        "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443?type=tcp&security=none#S1"
    protected val vless2 =
        "vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@s2.example.com:443?type=tcp&security=none#S2"
    protected val vless1RotatedRuntime =
        "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@s1.example.com:443?type=grpc&security=none#S1"
    protected val trojan1 =
        "trojan://secret-one@tr.example.com:443?security=tls&sni=tr.example.com#Trojan1"
    protected val trojan2 =
        "trojan://secret-two@tr.example.com:443?security=tls&sni=tr.example.com#Trojan2"
    protected val shadowsocks1 =
        "ss://YWVzLTEyOC1nY206cGFzcy1vbmU@ss.example.com:8388#SS1"
    protected val shadowsocks2 =
        "ss://YWVzLTEyOC1nY206cGFzcy10d28@ss.example.com:8388#SS2"
    protected val realityPublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    @BeforeEach
    fun setUp() {
        server.start()
        groupDao = FakeSubscriptionGroupDao()
        profileDao = FakeProxyProfileDao()
        rawUpdater = RawUpdater(
            okHttpClient = OkHttpClient(),
            groupDao = groupDao,
            profileDao = profileDao,
        )
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    protected fun group(id: Long = 1L): SubscriptionGroup {
        val g = SubscriptionGroup(id = id, name = "Test", subscriptionUrl = server.url("/sub").toString())
        groupDao.groups.add(g)
        return g
    }
}
