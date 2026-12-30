package ru.ozero.desktop.settings

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.CyberportalCatalog

internal class DesktopCyberportalCatalogTest {
    @Test
    fun `only the current open editor attempt may commit`() {
        val editor = SubscriptionEditor().apply { showDialog = true }
        val first = editor.nextAttempt()
        assertEquals(true, editor.isCurrentAttempt(first))
        editor.invalidateAttempt()
        assertEquals(false, editor.isCurrentAttempt(first))
        val second = editor.nextAttempt()
        editor.showDialog = false
        assertEquals(false, editor.isCurrentAttempt(second))
        editor.showDialog = true
        editor.invalidateAttempt()
        assertEquals(false, editor.isCurrentAttempt(second))
    }

    @Test
    fun `catalog import keeps existing groups and rejects redirects and oversized responses`() = runBlocking {
        val body = """{"success":true,"items":[""" +
            """{"id":"CP-001","label":"One","url":"${CyberportalCatalog.ORIGIN}/CP-001"},""" +
            """{"id":"CP-002","label":"Two","url":"${CyberportalCatalog.ORIGIN}/CP-002"}]}"""
        fun catalog(code: Int, contents: String) = DesktopCyberportalCatalog(
            OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code)
                    .message("test").body(contents.toResponseBody()).build()
            }.build(),
        )
        val existing = DesktopSubscriptionGroup(
            "existing", "Disabled", "${CyberportalCatalog.ORIGIN}/CP-001", autoUpdate = false,
        )
        val imported = catalog(200, body).groups(listOf(existing))
        assertEquals(existing, imported.first())
        assertEquals(listOf(existing.url, "${CyberportalCatalog.ORIGIN}/CP-002"), imported.map { it.url })
        assertEquals(imported, catalog(200, body).groups(imported))
        kotlin.test.assertFailsWith<IOException> { catalog(302, body).groups(listOf(existing)) }
        kotlin.test.assertFailsWith<IOException> { catalog(200, "x".repeat(262145)).groups(listOf(existing)) }
    }
}
