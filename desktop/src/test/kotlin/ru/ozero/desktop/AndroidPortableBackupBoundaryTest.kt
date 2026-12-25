package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.BackupWarpSerializer
import ru.ozero.corebackup.BackupWarpSlot
import ru.ozero.corebackup.toConnectionWarpConfig
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategies
import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategy
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginewarp.AwgParams
import ru.ozero.enginewarp.WarpConfig
import java.util.UUID

class AndroidPortableBackupBoundaryTest {
    private val previous = DesktopByeDpiSettings(
        args = "-s2 -An",
        hostsMode = DesktopByeDpiHostsMode.BLACKLIST,
        hosts = listOf("old.example"),
    )

    @Test
    fun `unrelated Android settings do not replace desktop configuration`() {
        listOf(
            JSONObject(),
            JSONObject().put("settings", JSONObject().put("ipv6Enabled", true)),
            JSONObject().put("strategy", JSONObject().put("settings", JSONObject())),
            backup(saved = emptyList()),
        ).forEach { root ->
            val result = AndroidByeDpiBackup.restore(root, previous)
            assertNull(result.settings)
            assertEquals(0, result.skipped)
        }
    }

    @Test
    fun `sparse legacy Android manual and host settings retain other desktop fields`() {
        val manual = restore(JSONObject().put("bydpiWinningArgs", "  -s7  -An  "))
        assertEquals(previous.copy(args = "-s7 -An"), manual)

        val hosts = restore(
            JSONObject().put("hostsMode", "WHITELIST")
                .put("hostsList", "new.example, ,new.example, backup.example"),
        )
        assertEquals(
            previous.copy(
                hostsMode = DesktopByeDpiHostsMode.WHITELIST,
                hosts = listOf("new.example", "backup.example"),
            ),
            hosts,
        )

        val default = restore(JSONObject().put("bydpiUseUiMode", false).put("bydpiWinningArgs", " "))
        assertEquals(previous.copy(args = EngineConfig.ByeDpi().args), default)
    }

    @Test
    fun `explicit modes restore Android defaults when their stored values are absent`() {
        val oldUi = ByeDpiUiSettings.DEFAULT.copy(maxConnections = 123)
        val original = previous.copy(uiSettings = oldUi)
        val command = AndroidByeDpiBackup.restore(backup(JSONObject().put("bydpiUseUiMode", false)), original)
        assertEquals(original.copy(args = EngineConfig.ByeDpi().args), command.settings)
        val ui = AndroidByeDpiBackup.restore(backup(JSONObject().put("bydpiUseUiMode", true)), original)
        assertEquals(original.copy(useUiMode = true, uiSettings = ByeDpiUiSettings.DEFAULT), ui.settings)
        val hosts = AndroidByeDpiBackup.restore(backup(JSONObject().put("hostsList", "new.example")), original)
        assertEquals(original.copy(hosts = listOf("new.example")), hosts.settings)
    }

    @Test
    fun `Android UI mode restores actual current builder arguments including legacy inferred mode`() {
        val ui = ByeDpiUiSettings.DEFAULT.copy(
            desyncMethod = ByeDpiUiSettings.DesyncMethod.SPLIT,
            splitPosition = 5,
            desyncUdp = true,
            udpFakeCount = 3,
        )
        val expected = previous.copy(useUiMode = true, uiSettings = ui)
        assertEquals(expected, restore(JSONObject().put("bydpiUiSettingsJson", ui.toJson())))
        assertEquals(
            expected.copy(args = "-s99"),
            restore(
                JSONObject().put("bydpiUseUiMode", true)
                    .put("bydpiUiSettingsJson", ui.toJson()).put("bydpiWinningArgs", "-s99"),
            ),
        )
        assertEquals(
            previous.copy(useUiMode = true),
            restore(JSONObject().put("bydpiUseUiMode", true)),
        )
    }

    @Test
    fun `Android import preserves both modes for later switching`() {
        val ui = ByeDpiUiSettings.DEFAULT.copy(maxConnections = 256)
        for (selected in listOf(true, false)) {
            val restored = restore(
                JSONObject().put("bydpiUseUiMode", selected)
                    .put("bydpiUiSettingsJson", ui.toJson()).put("bydpiWinningArgs", "-s7 -An"),
            )
            assertEquals(selected, restored.useUiMode)
            assertEquals(ui, restored.uiSettings)
            assertEquals("-s7 -An", restored.copy(useUiMode = false).effectiveArgs())
            assertEquals(
                previous.copy(useUiMode = true, uiSettings = ui).effectiveArgs(),
                restored.copy(useUiMode = true).effectiveArgs(),
            )
        }
    }

    @Test
    fun `inactive Linux command survives UI import while runtime validates selected mode`() {
        val restored = restore(
            JSONObject().put("bydpiUseUiMode", true)
                .put("bydpiUiSettingsJson", ByeDpiUiSettings.DEFAULT.toJson())
                .put("bydpiWinningArgs", "-F -An"),
        )
        assertEquals("-F -An", restored.args)
        assertTrue(restored.effectiveArgs().isNotBlank())
        if (!System.getProperty("os.name").orEmpty().contains("linux", ignoreCase = true)) {
            assertThrows(IllegalArgumentException::class.java) { restored.copy(useUiMode = false).effectiveArgs() }
        } else {
            assertEquals("-F -An", restored.copy(useUiMode = false).effectiveArgs())
        }
    }

    @Test
    fun `saved strategy import reports invalid existing UI settings without throwing`() {
        val invalid = previous.copy(
            useUiMode = true,
            uiSettings = ByeDpiUiSettings.DEFAULT.copy(
                desyncMethod = ByeDpiUiSettings.DesyncMethod.FAKE,
                fakeOffset = 1,
            ),
        )
        val result = AndroidByeDpiBackup.restore(backup(saved = listOf(row("-s9", "imported", true))), invalid)
        assertNull(result.settings)
        assertEquals(1, result.skipped)
    }

    @Test
    fun `incompatible Android active settings leave desktop settings and import independent saved strategy`() {
        val unknownUi = JSONObject(ByeDpiUiSettings.DEFAULT.toJson()).put("futureField", true)
        listOf(
            JSONObject().put("bydpiUseUiMode", "true"),
            JSONObject().put("bydpiWinningArgs", "--ip 0.0.0.0"),
            JSONObject().put("bydpiUseUiMode", true).put("bydpiUiSettingsJson", unknownUi.toString()),
            JSONObject().put("bydpiUseUiMode", true).put("bydpiUiSettingsJson", "{bad json"),
            JSONObject().put("bydpiUseUiMode", true).put("bydpiWinningArgs", 42),
            JSONObject().put("hostsMode", "FUTURE_MODE"),
            JSONObject().put("hostsList", "http://not-a-host.example"),
            JSONObject().put("hostsMode", "WHITELIST").put("hostsList", ""),
        ).forEach { settings ->
            val result = AndroidByeDpiBackup.restore(backup(settings, listOf(row("-s9", "imported", true))), previous)
            assertEquals(1, result.skipped, settings.toString())
            val restored = requireNotNull(result.settings)
            assertEquals(previous, restored.copy(savedStrategies = emptyList()))
            val imported = restored.savedStrategies.single()
            assertEquals("-s9", imported.args)
            assertEquals("imported", imported.name)
            assertTrue(imported.pinned)
        }
    }

    @Test
    fun `duplicate and invalid saved strategies cannot overwrite desktop identity or active settings`() {
        val entry = saved(1, "-s1")
        val current = previous.copy(savedStrategies = listOf(entry))
        val result = AndroidByeDpiBackup.restore(
            backup(
                saved = listOf(
                    row(" -s1 ", "Android duplicate", false),
                    row("  -s3  -An ", " portable name ", true),
                    row("--ip 0.0.0.0", "listener override", true),
                    row("-s4", "x".repeat(81), false),
                ),
            ),
            current,
        )
        assertEquals(2, result.skipped)
        val restored = requireNotNull(result.settings)
        assertEquals(current, restored.copy(savedStrategies = restored.savedStrategies.take(1)))
        val imported = restored.savedStrategies.last()
        assertEquals(2, restored.savedStrategies.size)
        assertEquals("-s3 -An", imported.args)
        assertEquals("portable name", imported.name)
        assertTrue(imported.pinned)
        assertTrue(imported.id != entry.id)
        assertTrue(imported.addedAtMillis > 0L)
    }

    @Test
    fun `full saved library rejects new entries without evicting a duplicate or pinned local entry`() {
        val current = previous.copy(
            savedStrategies = (1..DesktopSavedByeDpiStrategies.MAX_ENTRIES).map { saved(it, "-s$it") },
        )
        current.persistedJson()
        val result = AndroidByeDpiBackup.restore(
            backup(saved = listOf(row("-s100", "new", false), row("-s1", "duplicate", false))),
            current,
        )
        assertEquals(1, result.skipped)
        assertEquals(current, result.settings)
    }

    @Test
    fun `size-limited Android import keeps existing hosts instead of evicting them to save a strategy`() {
        val hosts = List(DesktopByeDpiSettings.MAX_HOSTS) { index ->
            listOf(
                "h$index".padEnd(63, 'a'),
                "b".repeat(63),
                "c".repeat(63),
                "d".repeat(60),
            ).joinToString(".")
        }
        val current = previous.copy(hosts = hosts)
        assertTrue(current.persistedJson().toString().toByteArray().size < DesktopByeDpiSettings.MAX_FILE_BYTES)
        val result = AndroidByeDpiBackup.restore(
            backup(saved = listOf(row("-s1 -n${hosts.first()}", "x".repeat(80), true))),
            current,
        )
        assertEquals(1, result.skipped)
        assertNull(result.settings)
        assertEquals(hosts, current.hosts)
    }

    private fun restore(settings: JSONObject): DesktopByeDpiSettings {
        val result = AndroidByeDpiBackup.restore(backup(settings), previous)
        assertEquals(0, result.skipped)
        return requireNotNull(result.settings)
    }

    private fun backup(settings: JSONObject = JSONObject(), saved: List<JSONObject>? = null): JSONObject =
        JSONObject().put("settings", settings).apply {
            if (saved != null) put("strategy", JSONObject().put("savedStrategies", JSONArray(saved)))
        }

    private fun row(args: String, name: String, pinned: Boolean): JSONObject =
        JSONObject().put("command", args).put("name", name).put("isPinned", pinned)

    private fun saved(index: Int, args: String): DesktopSavedByeDpiStrategy =
        DesktopSavedByeDpiStrategy(UUID(0, index.toLong()).toString(), "Local $index", args, true, 1L)
}

class AndroidWarpBackupBoundaryTest {
    @Test
    fun `all AWG fields survive JSON transfer and map to exact desktop connection parameters`() {
        val slot = warpSlot().copy(
            awgS3 = 64,
            awgS4 = 0,
            awgI1 = 13,
            awgI2 = 16,
            awgI3 = 19,
            awgI4 = 0,
            awgI5 = 23,
            awgI1Hex = "a101",
            awgI2Hex = "a202",
            awgI3Hex = "a303",
            awgI4Hex = "a404",
            awgI5Hex = "a505",
        )
        val restored = BackupWarpSerializer.fromJson(JSONObject(BackupWarpSerializer.toJson(slot).toString()))
        assertEquals(slot, restored)
        assertEquals(
            WarpConfig(
                privateKey = slot.privateKey,
                publicKey = slot.publicKey,
                peerPublicKey = slot.peerPublicKey,
                peerEndpoint = slot.peerEndpoint,
                interfaceAddressV4 = slot.interfaceAddressV4,
                interfaceAddressV6 = slot.interfaceAddressV6,
                accountLicense = slot.accountLicense,
                mtu = 1400,
                dnsServers = listOf("192.0.2.53", "2001:db8::53"),
                keepaliveSeconds = 42,
                awgParams = AwgParams(
                    junkPacketCount = 7,
                    junkPacketMinSize = 91,
                    junkPacketMaxSize = 163,
                    initPacketJunkSize = 9,
                    responsePacketJunkSize = 17,
                    initPacketMagicHeader = 2147483648L,
                    responsePacketMagicHeader = 2147483649L,
                    cookieReplyMagicHeader = 4294967294L,
                    transportMagicHeader = 4294967295L,
                    underloadPacketJunkSize = 64,
                    payloadPacketJunkSize = 0,
                    payloadPacketSizeCount1 = 13,
                    payloadPacketSizeCount2 = 16,
                    specialJunk3 = 19,
                    specialJunk4 = 0,
                    payloadPacketSizeCount3 = 23,
                    payloadHexI1 = "a101",
                    payloadHexI2 = "a202",
                    payloadHexI3 = "a303",
                    payloadHexI4 = "a404",
                    payloadHexI5 = "a505",
                ),
            ),
            restored.toConnectionWarpConfig(),
        )
    }

    @Test
    fun `legacy omitted optional AWG fields are not manufactured in the archive but use connection defaults`() {
        val json = BackupWarpSerializer.toJson(warpSlot())
        listOf("awgS3", "awgS4", "awgI1", "awgI2", "awgI3", "awgI4", "awgI5").forEach {
            assertFalse(json.has(it))
        }
        for (index in 1..5) assertFalse(json.has("awgI${index}Hex"))
        json.remove("dnsServers")
        json.remove("mtu")
        json.remove("keepalive")
        json.remove("pub")
        json.remove("license")
        json.remove("isActive")
        val restored = BackupWarpSerializer.fromJson(json)
        assertEquals(
            warpSlot().copy(
                isActive = false,
                publicKey = "",
                accountLicense = "",
                mtu = 1280,
                dnsServers = listOf("1.1.1.1", "1.0.0.1"),
                keepaliveSeconds = 25,
            ),
            restored,
        )
        assertEquals(
            AwgParams(
                junkPacketCount = 7,
                junkPacketMinSize = 91,
                junkPacketMaxSize = 163,
                initPacketJunkSize = 9,
                responsePacketJunkSize = 17,
                initPacketMagicHeader = 2147483648L,
                responsePacketMagicHeader = 2147483649L,
                cookieReplyMagicHeader = 4294967294L,
                transportMagicHeader = 4294967295L,
            ),
            restored.toConnectionWarpConfig().awgParams,
        )
        val explicit = BackupWarpSerializer.fromJson(json.put("dnsServers", JSONArray()).put("awgS4", 0))
        assertEquals(emptyList<String>(), explicit.dnsServers)
        assertEquals(0, explicit.awgS4)
        assertNull(explicit.awgS3)
    }

    @Test
    fun `invalid missing or duplicate legacy AWG magic headers cannot build a runnable connection`() {
        val missing = BackupWarpSerializer.toJson(warpSlot()).apply { remove("awgH1") }
        assertThrows(IllegalArgumentException::class.java) {
            BackupWarpSerializer.fromJson(missing).toConnectionWarpConfig()
        }
        val duplicate = BackupWarpSerializer.toJson(warpSlot()).put("awgH1", 2147483649L)
        assertThrows(IllegalArgumentException::class.java) {
            BackupWarpSerializer.fromJson(duplicate).toConnectionWarpConfig()
        }
    }

    private fun warpSlot(): BackupWarpSlot = BackupWarpSlot(
        id = "12345678-1234-1234-1234-123456789abc",
        name = "Synthetic alternate WARP",
        isActive = true,
        privateKey = "synthetic-private-key",
        publicKey = "synthetic-public-key",
        peerPublicKey = "synthetic-peer-key",
        peerEndpoint = "192.0.2.19:2408",
        interfaceAddressV4 = "10.64.0.3/32",
        interfaceAddressV6 = "fd00::3/128",
        accountLicense = "synthetic-license",
        mtu = 1400,
        dnsServers = listOf("192.0.2.53", "2001:db8::53"),
        keepaliveSeconds = 42,
        awgJc = 7,
        awgJmin = 91,
        awgJmax = 163,
        awgS1 = 9,
        awgS2 = 17,
        awgH1 = 2147483648L,
        awgH2 = 2147483649L,
        awgH3 = 4294967294L,
        awgH4 = 4294967295L,
    )
}
