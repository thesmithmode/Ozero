package ru.ozero.desktop.settings

import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.enginewarp.draftFromConfig

class DesktopWarpProfileEditorTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `edited profile fields survive private store round trip`() {
        val original = slot()
        val draft = draftFromConfig(original.profile.config, original.id, original.name).copy(
            name = "  Edited profile  ",
            addressV4 = "10.64.0.9/32",
            addressV6 = "2001:db8::9/128",
            dns = "9.9.9.9, 149.112.112.112",
            mtu = "1360",
            endpoint = "203.0.113.8:2408",
            peerPublicKey = "peer-key-updated",
            keepalive = "30",
            jc = "8",
            jmin = "120",
            jmax = "240",
            s1 = "16",
            s2 = "24",
            h1 = "11",
            h2 = "12",
            h3 = "13",
            h4 = "14",
        )

        val edited = editDesktopWarpProfile(original, draft)
        assertEquals("Edited profile", edited?.name)
        val file = directory.resolve("warp-profiles.json")
        DesktopWarpProfileStore(file).save(listOf(checkNotNull(edited)))
        val loaded = DesktopWarpProfileStore(file).load().single().profile.config

        assertEquals("10.64.0.9/32", loaded.interfaceAddressV4)
        assertEquals("2001:db8::9/128", loaded.interfaceAddressV6)
        assertEquals(listOf("9.9.9.9", "149.112.112.112"), loaded.dnsServers)
        assertEquals(1360, loaded.mtu)
        assertEquals("203.0.113.8:2408", loaded.peerEndpoint)
        assertEquals("peer-key-updated", loaded.peerPublicKey)
        assertEquals(30, loaded.keepaliveSeconds)
        assertEquals(8, loaded.awgParams.junkPacketCount)
        assertEquals(120, loaded.awgParams.junkPacketMinSize)
        assertEquals(240, loaded.awgParams.junkPacketMaxSize)
        assertEquals(16, loaded.awgParams.initPacketJunkSize)
        assertEquals(24, loaded.awgParams.responsePacketJunkSize)
        assertEquals(11L, loaded.awgParams.initPacketMagicHeader)
        assertEquals(12L, loaded.awgParams.responsePacketMagicHeader)
        assertEquals(13L, loaded.awgParams.cookieReplyMagicHeader)
        assertEquals(14L, loaded.awgParams.transportMagicHeader)
    }

    @Test
    fun `invalid numeric and parser fields are rejected without defaults`() {
        val slot = slot()
        val draft = draftFromConfig(slot.profile.config, slot.id, slot.name)

        assertNull(editDesktopWarpProfile(slot, draft.copy(jc = "invalid")))
        assertNull(editDesktopWarpProfile(slot, draft.copy(jc = "999")))
        assertNull(editDesktopWarpProfile(slot, draft.copy(privateKey = "")))
        assertNull(editDesktopWarpProfile(slot, draft.copy(slotId = UUID.randomUUID().toString())))
        assertNull(editDesktopWarpProfile(slot, draft.copy(name = "../outside")))
        assertNull(editDesktopWarpProfile(slot, draft.copy(name = "..\\outside")))
    }

    @Test
    fun `every numeric draft field rejects values outside its integer range`() {
        val slot = slot()
        val draft = draftFromConfig(slot.profile.config, slot.id, slot.name)
        val invalidDrafts = listOf(
            "mtu" to draft.copy(mtu = "2147483648"),
            "keepalive" to draft.copy(keepalive = "2147483648"),
            "jc" to draft.copy(jc = "2147483648"),
            "jmin" to draft.copy(jmin = "2147483648"),
            "jmax" to draft.copy(jmax = "2147483648"),
            "s1" to draft.copy(s1 = "2147483648"),
            "s2" to draft.copy(s2 = "2147483648"),
            "h1" to draft.copy(h1 = "9223372036854775808"),
            "h2" to draft.copy(h2 = "9223372036854775808"),
            "h3" to draft.copy(h3 = "9223372036854775808"),
            "h4" to draft.copy(h4 = "9223372036854775808"),
        )

        invalidDrafts.forEach { (field, invalidDraft) ->
            assertNull(editDesktopWarpProfile(slot, invalidDraft), field)
        }
    }

    private fun slot(): DesktopWarpProfileSlot = DesktopWarpProfileSlot(
        id = UUID.randomUUID().toString(),
        name = "Imported",
        profile = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1
                MTU = 1280
                Jc = 5
                Jmin = 100
                Jmax = 200

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = 198.51.100.1:2408
                PersistentKeepalive = 25
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        },
    )
}
