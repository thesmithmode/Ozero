package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginebyedpi.ByeDpiUiArgsBuilder
import ru.ozero.enginescore.settings.ByeDpiUiSettings

class DesktopByeDpiSettingsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `stored settings retain legacy empty strategies and normalize hosts`() {
        val path = directory.resolve("legacy.json")
        val store = DesktopByeDpiSettingsStore(path)
        val legacy = JSONObject().put("version", 2).put("args", "-s2")
            .put("hostsMode", "DISABLED").put("hosts", JSONArray().put(" example.com ").put("example.com"))
            .put("savedStrategies", JSONArray())
        Files.writeString(path, legacy.toString())
        val loaded = store.load()
        assertEquals(listOf("example.com"), loaded.hosts)
        assertEquals(emptyList<DesktopSavedByeDpiStrategy>(), loaded.savedStrategies)
        assertEquals(legacy.toString(), Files.readString(path))
    }

    @Test
    fun `policy DNS chooses the primary IPv4 and Auto inherits the routing preference`() {
        val store = DesktopByeDpiSettingsStore(directory.resolve("dns.json"))
        val settings = DesktopByeDpiSettings(dnsServers = listOf("45.90.28.168", "45.90.30.168"))
        store.save(settings)
        val loaded = store.load()
        assertEquals(settings, loaded)
        assertEquals("45.90.28.168", loaded.policyDnsAddress("77.88.8.8"))
        assertEquals(false, JSONObject(loaded.runtimeConfig()).has("dnsServers"))
        val backup = DesktopBackupData(DesktopUserPreferences(), emptyList(), byeDpiSettings = loaded)
        val password = "settings round trip".toCharArray()
        val archived = DesktopBackupArchive.encrypt(backup, password)
        assertEquals(settings, DesktopBackupArchive.decrypt(archived, password).byeDpiSettings)
        for (invalid in listOf("resolver.example", "300.1.1.1", "::1", "8.8.8.8:53")) {
            assertThrows(IllegalArgumentException::class.java) {
                store.save(settings.copy(dnsServers = listOf("9.9.9.9", invalid)))
            }
            assertEquals(settings, store.load())
        }
        store.save(settings.copy(dnsServers = emptyList()))
        assertEquals("77.88.8.8", store.load().policyDnsAddress("77.88.8.8"))
    }

    @Test
    fun `DNS settings reject missing malformed or unexpected resolver data without rewriting the file`() {
        val path = directory.resolve("dns.json")
        val store = DesktopByeDpiSettingsStore(path)
        val settings = DesktopByeDpiSettings(useUiMode = true, dnsServers = listOf("1.1.1.1"))
        store.save(settings)
        val valid = Files.readString(path)
        assertEquals(4, JSONObject(valid).getInt("version"))
        for (invalid in listOf(
            JSONObject(valid).apply { remove("dnsServers") },
            JSONObject(valid).put("dnsServers", JSONArray()),
            JSONObject(valid).put("dnsServers", JSONArray().put("1.1.1.1").put("invalid")),
            JSONObject(valid).put("dnsServers", JSONArray().put(7)),
            JSONObject(valid).put("dnsServers", JSONArray(List(9) { "1.1.1.1" })),
            JSONObject(valid).put("version", 3),
        )) {
            Files.writeString(path, invalid.toString())
            assertThrows(IOException::class.java) { store.load() }
            assertEquals(invalid.toString(), Files.readString(path))
        }
        val legacy = JSONObject(valid).put("version", 3).apply { remove("dnsServers") }
        Files.writeString(path, legacy.toString())
        assertEquals(settings.copy(dnsServers = emptyList()), store.load())
        assertEquals(legacy.toString(), Files.readString(path))
    }

    @Test
    fun persistsUiArgumentsAndHostsAndBuildsValidatedRuntimeConfig() {
        val settings = DesktopByeDpiSettings(
            args = "-Kt,h -s2+h -An",
            hostsMode = DesktopByeDpiHostsMode.WHITELIST,
            hosts = listOf("example.com", "cdn.example.com"),
        )
        val store = DesktopByeDpiSettingsStore(directory.resolve("byedpi.json"))

        store.save(settings)

        assertEquals(settings, store.load())
        val config = JSONObject(settings.runtimeConfig())
        assertEquals(settings.args, config.getString("args"))
        assertEquals(0, config.getInt("socksPort"))
        assertEquals("WHITELIST", config.getString("hostsMode"))
        assertEquals(2, config.getJSONArray("hosts").length())
    }

    @Test
    fun `legacy command survives ui mode save and both modes survive reload`() {
        val path = directory.resolve("byedpi-migration.json")
        val store = DesktopByeDpiSettingsStore(path)
        val legacy = DesktopByeDpiSettings(args = "-Kt,h -o2")
        store.save(legacy)
        assertEquals(1, JSONObject(Files.readString(path)).getInt("version"))
        val loaded = store.load()
        assertEquals(false, loaded.useUiMode)
        assertEquals(legacy.args, loaded.effectiveArgs())

        val ui = ByeDpiUiSettings.DEFAULT.copy(splitPosition = 3)
        val selected = loaded.copy(useUiMode = true, uiSettings = ui)
        store.save(selected)
        assertEquals(3, JSONObject(Files.readString(path)).getInt("version"))
        val reloaded = store.load()
        assertEquals(selected, reloaded)
        assertEquals(legacy.args, reloaded.args)
        assertEquals(ByeDpiUiArgsBuilder.buildArgsOnly(ui).joinToString(" "), reloaded.effectiveArgs())
        assertEquals(reloaded.effectiveArgs(), JSONObject(reloaded.runtimeConfig()).getString("args"))

        store.save(reloaded.copy(useUiMode = false))
        val commandMode = store.load()
        assertEquals(legacy.args, commandMode.effectiveArgs())
        assertEquals(ui, commandMode.uiSettings)
    }

    @Test
    fun `version two command and saved strategies remain in command mode`() {
        val path = directory.resolve("byedpi-v2.json")
        val store = DesktopByeDpiSettingsStore(path)
        val strategy = DesktopSavedByeDpiStrategy(
            "a7394e6e-b322-4bbc-bd04-770d053b13c9", "saved", "-s7 -An", false, 1L,
        )
        val original = DesktopByeDpiSettings(args = "-s3 -An", savedStrategies = listOf(strategy))
        store.save(original)
        assertEquals(2, JSONObject(Files.readString(path)).getInt("version"))
        val restored = store.load()
        assertEquals(original, restored)
        assertEquals("-s3 -An", restored.effectiveArgs())
        assertEquals(false, restored.useUiMode)
    }

    @Test
    fun `ui settings reject ignored or unsupported values before saving`() {
        val store = DesktopByeDpiSettingsStore(directory.resolve("unsupported.json"))
        val invalidSni = ByeDpiUiSettings.DEFAULT.copy(
            desyncMethod = ByeDpiUiSettings.DesyncMethod.FAKE,
            fakeSni = "bad host",
        )
        val failure = assertThrows(IllegalArgumentException::class.java) {
            store.save(DesktopByeDpiSettings(useUiMode = true, uiSettings = invalidSni))
        }
        assertTrue(failure.message.orEmpty().contains("fake SNI"))
        val offsetFailure = assertThrows(IllegalArgumentException::class.java) {
            store.save(
                DesktopByeDpiSettings(
                    useUiMode = true,
                    uiSettings = ByeDpiUiSettings.DEFAULT.copy(
                        desyncMethod = ByeDpiUiSettings.DesyncMethod.FAKE,
                        fakeOffset = 1,
                    ),
                ),
            )
        }
        assertTrue(offsetFailure.message.orEmpty().contains("Fake Offset"))
        if (!System.getProperty("os.name").orEmpty().contains("linux", ignoreCase = true)) {
            for ((settings, label) in listOf(
                ByeDpiUiSettings.DEFAULT.copy(tcpFastOpen = true) to "TCP Fast Open",
                ByeDpiUiSettings.DEFAULT.copy(dropSack = true) to "Drop SACK",
            )) {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    store.save(DesktopByeDpiSettings(useUiMode = true, uiSettings = settings))
                }
                assertTrue(failure.message.orEmpty().contains(label))
            }
        }
        assertTrue(Files.notExists(directory.resolve("unsupported.json")))
    }

    @Test
    fun `invalid simple-mode numbers never replace stored command or inactive UI state`() {
        val path = directory.resolve("byedpi-numbers.json")
        val store = DesktopByeDpiSettingsStore(path)
        val previous = DesktopByeDpiSettings(args = "-s7 -An", useUiMode = false)
        store.save(previous)
        val original = Files.readString(path)
        val defaults = ByeDpiUiSettings.DEFAULT
        val invalid = listOf(
            defaults.copy(maxConnections = -1),
            defaults.copy(bufferSize = -1),
            defaults.copy(defaultTtl = -1),
            defaults.copy(fakeTtl = -1),
            defaults.copy(udpFakeCount = -1),
        )
        for (settings in invalid) {
            for (selected in listOf(false, true)) {
                assertThrows(IllegalArgumentException::class.java) {
                    store.save(previous.copy(useUiMode = selected, uiSettings = settings))
                }
                assertEquals(original, Files.readString(path))
                assertEquals(previous, store.load())
            }
        }
    }

    @Test
    fun rejectsUnsupportedArgumentsAndInvalidHostsBeforeRuntime() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSettings(args = "--daemon").runtimeConfig()
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSettings(hosts = listOf("bad host.example")).runtimeConfig()
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.WHITELIST).runtimeConfig()
        }
    }

    @Test
    fun `missing settings use defaults while malformed documents remain available for recovery`() {
        val path = directory.resolve("byedpi.json")
        val store = DesktopByeDpiSettingsStore(path)
        val fresh = store.load()
        assertEquals(DesktopByeDpiSettings(useUiMode = true), fresh)
        assertEquals(
            ByeDpiUiArgsBuilder.buildArgsOnly(ByeDpiUiSettings.DEFAULT).joinToString(" "),
            fresh.effectiveArgs(),
        )
        assertTrue(Files.notExists(path))
        store.save(DesktopByeDpiSettings())
        val valid = Files.readString(path)
        val corrupt = listOf(
            "{",
            JSONObject(valid).put("version", 2),
            JSONObject(valid).put("version", "1"),
            JSONObject(valid).put("version", 1.5),
            JSONObject(valid).put("extra", false),
            JSONObject(valid).put("args", 7),
            JSONObject(valid).put("args", "--daemon"),
            JSONObject(valid).put("hostsMode", "UNKNOWN"),
            JSONObject(valid).put("hostsMode", "WHITELIST"),
            JSONObject(valid).put("hosts", true),
            JSONObject(valid).put("hosts", JSONArray().put(7)),
            JSONObject(valid).put("hosts", JSONArray().put("bad host")),
        )
        corrupt.forEachIndexed { index, document ->
            Files.writeString(path, document.toString())
            val failure = assertThrows(IOException::class.java) { store.load() }
            assertEquals("ByeDPI settings file is invalid", failure.message, "case $index")
            assertEquals(document.toString(), Files.readString(path))
        }
        store.save(DesktopByeDpiSettings(hosts = listOf(" example.org ", "example.org")))
        assertEquals(listOf("example.org"), store.load().hosts)
    }

    @Test
    fun `serialized size includes JSON overhead and failed replacement keeps the last valid settings`() {
        val path = directory.resolve("byedpi.json")
        val store = DesktopByeDpiSettingsStore(path)
        val initial = DesktopByeDpiSettings()
        store.save(initial)
        val original = Files.readString(path)
        val hosts = List(DesktopByeDpiSettings.MAX_HOSTS) { index ->
            listOf(index.toString().padStart(63, 'a'), "b".repeat(63), "c".repeat(63), "d".repeat(61))
                .joinToString(".")
        }
        val failure = assertThrows(IOException::class.java) { store.save(initial.copy(hosts = hosts)) }
        assertEquals("ByeDPI settings exceed size limit", failure.message)
        assertEquals(original, Files.readString(path))
        Files.writeString(path, original.padEnd(DesktopByeDpiSettings.MAX_FILE_BYTES.toInt()))
        assertEquals(initial, store.load())
        Files.writeString(path, Files.readString(path) + " ")
        val readFailure = assertThrows(IOException::class.java) { store.load() }
        assertEquals(failure.message, readFailure.message)
    }

    @Test
    fun `store refuses directory targets for both read and replacement`() {
        val path = Files.createDirectory(directory.resolve("byedpi.json"))
        val marker = Files.writeString(path.resolve("marker"), "unchanged")
        val store = DesktopByeDpiSettingsStore(path)
        val read = assertThrows(IOException::class.java) { store.load() }
        val write = assertThrows(IOException::class.java) { store.save(DesktopByeDpiSettings()) }
        assertEquals("ByeDPI settings path is not a regular file", read.message)
        assertEquals(read.message, write.message)
        assertEquals("unchanged", Files.readString(marker))
    }
}
