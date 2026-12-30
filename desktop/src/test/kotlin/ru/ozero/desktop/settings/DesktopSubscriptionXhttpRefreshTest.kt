package ru.ozero.desktop.settings

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopSubscriptionXhttpRefreshTest {
    @Test
    fun `refresh retains valid mixed profiles and stable distinct xhttp identities`() {
        val server = MockWebServer()
        server.start()
        try {
            val base = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443"
            val ordinary = "$base?encryption=none&security=tls#Ordinary"
            val first = "$base?type=xhttp&security=tls&path=%2Fa#First"
            val second = "$base?type=splithttp&security=tls&path=%2Fb#Second"
            val invalid = "$base?type=xhttp&security=tls&mode=unsupported#Invalid"
            val mixed = listOf(ordinary, first, invalid, second)
            server.enqueue(MockResponse().setBody(mixed.joinToString("\n")))
            server.enqueue(MockResponse().setBody(mixed.joinToString("\n").replace("#First", "#Renamed")))
            server.enqueue(MockResponse().setBody(invalid))
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val client = DesktopSubscriptionClient()
            val initial = client.refresh(group, now = 100L)
            assertEquals(listOf("Ordinary", "First", "Second"), initial.profiles.map { it.name })
            assertNull(initial.profiles[0].importedXhttpJson)
            assertNotNull(initial.profiles[1].importedXhttpBean())
            assertNotNull(initial.profiles[2].importedXhttpBean())
            assertNotEquals(initial.profiles[1].id, initial.profiles[2].id)
            val renamed = client.refresh(initial, now = 200L)
            assertEquals(listOf("Ordinary", "Renamed", "Second"), renamed.profiles.map { it.name })
            assertEquals(initial.profiles.map { it.id }, renamed.profiles.map { it.id })
            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                client.refresh(renamed, now = 300L)
            }
            assertEquals("no_profiles", failure.errorCode)
            assertEquals(listOf("Ordinary", "Renamed", "Second"), renamed.profiles.map { it.name })
        } finally {
            server.shutdown()
        }
    }
}
