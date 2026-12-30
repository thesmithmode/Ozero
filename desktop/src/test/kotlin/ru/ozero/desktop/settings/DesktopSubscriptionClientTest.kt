package ru.ozero.desktop.settings

import java.util.Base64
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

class DesktopSubscriptionClientTest {
    @Test
    fun `refresh finds a supported profile after unsupported entries`() {
        val server = MockWebServer()
        server.start()
        try {
            val unsupported = (0..50).map { index ->
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443?encryption=custom"
            }
            val valid = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?encryption=none#Valid"
            server.enqueue(MockResponse().setBody(unsupported.plus(valid).joinToString("\n")))
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val updated = DesktopSubscriptionClient().refresh(group)
            assertEquals(listOf("Valid"), updated.profiles.map { it.name })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh parses a supported VLESS server and subscription quota`() {
        val server = MockWebServer()
        server.start()
        try {
            val links = "vless://00000000-0000-4000-8000-000000000000@node.example:443?" +
                "encryption=none&security=tls&sni=node.example#Primary"
            server.enqueue(
                MockResponse()
                    .addHeader("Subscription-Userinfo", "upload=10; download=20; total=100; expire=123456")
                    .setBody(Base64.getEncoder().encodeToString(links.toByteArray())),
            )
            val group = DesktopSubscriptionGroup(
                id = "sub-a",
                name = "Primary",
                url = server.url("/sub").toString(),
            )

            val updated = DesktopSubscriptionClient().refresh(group, now = 99_000L)

            assertEquals(99_000L, updated.lastUpdated)
            assertEquals(1, updated.serverCount)
            assertEquals(1, updated.profiles.size)
            assertEquals(30L, updated.bytesUsed)
            assertEquals(70L, updated.bytesRemaining)
            assertEquals(123_456L, updated.expiryDate)
            val profile = SingboxDesktopProfile.parse(updated.profiles.single().profileJson)
            assertEquals(10_818, profile.socksPort)
            assertEquals(listOf("node.example"), profile.upstreamHosts)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh reports no supported profiles instead of retaining an empty result`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("not a subscription"))
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Primary", url = server.url("/sub").toString())

            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                DesktopSubscriptionClient().refresh(group)
            }

            assertEquals("no_profiles", failure.errorCode)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh bounds the number of persisted subscription servers`() {
        val server = MockWebServer()
        server.start()
        try {
            val links = (0..50).joinToString("\n") { index ->
                "vless://00000000-0000-4000-8000-000000000000@node$index.example:443" +
                    "?encryption=none&security=tls&sni=node$index.example#Node$index"
            }
            server.enqueue(MockResponse().setBody(Base64.getEncoder().encodeToString(links.toByteArray())))
            val group = DesktopSubscriptionGroup(
                id = "sub-a",
                name = "Primary",
                url = server.url("/sub").toString(),
            )

            val updated = DesktopSubscriptionClient().refresh(group)

            assertEquals(DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP, updated.profiles.size)
        } finally {
            server.shutdown()
        }
    }
}
