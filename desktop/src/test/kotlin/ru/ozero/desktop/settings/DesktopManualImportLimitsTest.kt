package ru.ozero.desktop.settings

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopManualImportLimitsTest {
    private fun link(index: Int) =
        "vless://00000000-0000-4000-8000-000000000000@node$index.example:443?" +
            "encryption=none&security=tls&sni=node$index.example#Node$index"

    @Test
    fun `manual import retains first 2000 supported profiles including repeats and local storage round trips`() {
        val unsupported = link(3000).replace("encryption=none", "encryption=unsupported")
        val links = (0..2000).map(::link).toMutableList().apply {
            add(1, link(0).replace("#Node0", "#Another"))
            add(2, unsupported)
            add(3, link(3001).replace("encryption=none", "encryption=unsupported"))
        }.joinToString("\n")
        val group = prepareDesktopManualSingboxGroup(emptyList(), "Local", links)
        assertEquals(listOf("Node0", "Another") + (1 until 1999).map { "Node$it" }, group.profiles.map { it.name })
        assertEquals(2000, group.profiles.map { it.id }.distinct().size)
        assertEquals(null, group.profiles[0].localOccurrence)
        assertEquals(1, group.profiles[1].localOccurrence)
        val store = DesktopSubscriptionStore(Files.createTempDirectory("manual-limits").resolve("store.json"))
        store.save(listOf(group))
        assertEquals(group, store.load().single())
        val retained = group.copy(profiles = group.profiles.drop(1))
        store.save(listOf(retained))
        assertEquals(retained.profiles.first().id, store.load().single().profiles.first().id)
        assertThrows(IllegalArgumentException::class.java) {
            store.validateForBackup(
                listOf(retained.copy(url = "https://example.com/sub", profiles = retained.profiles.take(1))),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            val modified = retained.profiles.first().copy(localOccurrence = 2)
            store.validateForBackup(listOf(retained.copy(profiles = listOf(modified))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.validateForBackup(listOf(group.copy(url = "https://example.com/sub")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            val duplicate = group.profiles.first()
            store.validateForBackup(listOf(group.copy(profiles = listOf(duplicate, duplicate))))
        }
    }

    @Test
    fun `repeated Xhttp profiles have distinct persistent identities`() {
        val link = "vless://00000000-0000-4000-8000-000000000000@node.example:443?" +
            "type=xhttp&security=tls&path=%2Fa#First"
        val group = prepareDesktopManualSingboxGroup(emptyList(), "Local", "$link\n$link")
        assertEquals(2, group.profiles.map { it.id }.distinct().size)
        val store = DesktopSubscriptionStore(Files.createTempDirectory("manual-xhttp").resolve("store.json"))
        store.save(listOf(group))
        assertEquals(group, store.load().single())
    }

    @Test
    fun `manual import rejects insecure TLS aliases and keeps saved groups`() {
        val store = DesktopSubscriptionStore(Files.createTempDirectory("manual-tls").resolve("store.json"))
        val saved = importDesktopManualSingboxGroup(store, emptyList(), "Saved", link(0))
        val aliases = listOf(
            "allowInsecure", "allow-insecure", "allow_insecure", "insecure",
            "skip-cert-verify", "skipCertVerify", "skip_cert_verify",
        )
        aliases.forEach { alias ->
            listOf("", "&type=xhttp&path=%2Fa").forEach { transport ->
                val unsafe = link(1).replace("#Node1", "$transport&$alias=1#Unsafe")
                val failure = assertThrows(DesktopSingboxShareImportException::class.java) {
                    importDesktopManualSingboxGroup(store, saved, "Unsafe", unsafe)
                }
                assertEquals("insecure_tls", failure.errorCode, alias)
                assertEquals(saved, store.load())
            }
        }
    }

    @Test
    fun `manual mixed import rejects insecure ordinary and Xhttp links`() {
        val store = DesktopSubscriptionStore(Files.createTempDirectory("manual-mixed-tls").resolve("store.json"))
        val saved = importDesktopManualSingboxGroup(store, emptyList(), "Saved", link(0))
        val unsafe = link(1).replace("#Node1", "&allowInsecure=1#Unsafe")
        val unsafeXhttp = link(2).replace("#Node2", "&type=xhttp&path=%2Fa&insecure=1#UnsafeXhttp")
        listOf(unsafe, unsafeXhttp).forEach { insecure ->
            val failure = assertThrows(DesktopSingboxShareImportException::class.java) {
                importDesktopManualSingboxGroup(store, saved, "Unsafe", "${link(3)}\n$insecure")
            }
            assertEquals("insecure_tls", failure.errorCode)
            assertEquals(saved, store.load())
        }
    }

    @Test
    fun `manual input has distinct errors and a two MiB byte boundary`() {
        val unsupported = link(1).replace("encryption=none", "encryption=unsupported")
        val cases = listOf(
            " " to "empty",
            "not a link" to "invalid",
            unsupported to "unsupported",
            "Я".repeat(1024 * 1024 + 1) to "too_large",
        )
        cases.forEach { (text, expected) ->
            val failure = assertThrows(DesktopSingboxShareImportException::class.java) {
                DesktopSingboxShareLinkImporter.parseManual(text, "group")
            }
            assertEquals(expected, failure.errorCode)
        }
        val prefix = link(1) + "\n#"
        val text = prefix + "x".repeat(DesktopSingboxShareLinkImporter.MAX_MANUAL_INPUT_BYTES - prefix.length)
        assertEquals(1, DesktopSingboxShareLinkImporter.parseManual(text, "group").size)
    }

    @Test
    fun `manual documents follow Android parsing for unsupported and malformed input`() {
        val cases = listOf(
            """{"outbounds":[{"type":"wireguard","tag":"wg"}]}""" to "invalid",
            """{"outbounds":[{"type":"wireguard"}""" to "invalid",
            "proxies:\n  - name: wg\n    type: wireguard\n    server: node.example\n    port: 443" to "invalid",
            "proxies: [" to "invalid",
        )
        cases.forEach { (text, expected) ->
            val failure = assertThrows(DesktopSingboxShareImportException::class.java) {
                DesktopSingboxShareLinkImporter.parseManual(text, "group")
            }
            assertEquals(expected, failure.errorCode, text)
        }
    }
}
