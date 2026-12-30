package ru.ozero.app.di

import java.io.IOException
import java.net.URI
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.singboxsubscription.parser.CyberportalHttp
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AndroidCyberportalCatalogTest {
    @Test
    fun `catalog client uses only fixed address and rejects redirects and oversized responses`() = runBlocking {
        val calls = mutableListOf<String>()
        var status = 200
        var content = """{"success":true,"items":[{"id":"CP-001","url":"${CyberportalCatalog.ORIGIN}/CP-001"}]}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture").body(content.toResponseBody()).build()
        }.build()
        val client = CyberportalHttp(http, CyberportalCatalog.CATALOG_URL)
        val body = client.get(URI(CyberportalCatalog.CATALOG_URL), true)
        assertEquals("CP-001", CyberportalCatalog { _, _ -> body }.fetch().single().id)
        status = 302
        assertFailsWith<IOException> { client.get(URI(CyberportalCatalog.CATALOG_URL), true) }
        status = 200
        content = "x".repeat(262145)
        assertFailsWith<IOException> { client.get(URI(CyberportalCatalog.CATALOG_URL), true) }
        assertEquals(List(3) { CyberportalCatalog.CATALOG_URL }, calls)
    }
}
