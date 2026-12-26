package ru.ozero.desktop.settings

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.enginewarp.draftFromConfig

class DesktopWarpProfileEditorValidationMatrixTest {
    @Test
    fun `editor rejects each missing required field and malformed profile field`() {
        val slot = slot()
        val draft = draftFromConfig(slot.profile.config, slot.id, slot.name)
        val invalid = listOf(
            "private key" to draft.copy(privateKey = " "),
            "peer key" to draft.copy(peerPublicKey = "\t"),
            "endpoint" to draft.copy(endpoint = "\n"),
            "IPv4 address" to draft.copy(addressV4 = " "),
            "IPv4 syntax" to draft.copy(addressV4 = "not-an-address"),
            "IPv6 syntax" to draft.copy(addressV6 = "not-an-address"),
            "IPv6 in IPv4 field" to draft.copy(addressV4 = "2001:db8::1/128"),
            "IPv4 in IPv6 field" to draft.copy(addressV6 = "192.0.2.1/32"),
            "endpoint syntax" to draft.copy(endpoint = "not-an-endpoint"),
        )

        invalid.forEach { (field, candidate) -> assertNull(editDesktopWarpProfile(slot, candidate), field) }
    }

    @Test
    fun `editor rejects nonnumeric text in every integer and long field`() {
        val slot = slot()
        val draft = draftFromConfig(slot.profile.config, slot.id, slot.name)
        val invalid = listOf(
            "MTU" to draft.copy(mtu = "not-an-int"),
            "keepalive" to draft.copy(keepalive = "not-an-int"),
            "junk count" to draft.copy(jc = "not-an-int"),
            "junk minimum" to draft.copy(jmin = "not-an-int"),
            "junk maximum" to draft.copy(jmax = "not-an-int"),
            "init junk size" to draft.copy(s1 = "not-an-int"),
            "response junk size" to draft.copy(s2 = "not-an-int"),
            "init magic header" to draft.copy(h1 = "not-a-long"),
            "response magic header" to draft.copy(h2 = "not-a-long"),
            "cookie magic header" to draft.copy(h3 = "not-a-long"),
            "transport magic header" to draft.copy(h4 = "not-a-long"),
        )

        invalid.forEach { (field, candidate) -> assertNull(editDesktopWarpProfile(slot, candidate), field) }
    }

    @Test
    fun `editor accepts public key changes while preserving runtime identity and routes`() {
        val slot = slot()
        val enteredPublicKey = "fixture-public-key"
        val draft = draftFromConfig(slot.profile.config, slot.id, slot.name).copy(
            name = "x".repeat(64),
            publicKey = enteredPublicKey,
        )

        val edited = editDesktopWarpProfile(slot, draft)

        assertNotNull(edited)
        assertEquals("x".repeat(64), edited?.name)
        val updated = checkNotNull(edited).profile.config
        assertTrue(updated.publicKey == enteredPublicKey)
        assertTrue(updated.privateKey == slot.profile.config.privateKey)
        assertTrue(updated.peerPublicKey == slot.profile.config.peerPublicKey)
        assertEquals(slot.profile.config.allowedIps, updated.allowedIps)
        assertEquals(slot.profile.runtimeConfig(), edited.profile.runtimeConfig())
    }

    @Test
    fun `editor rejects unsafe names after trimming and mismatched slot identity`() {
        val slot = slot()
        val draft = draftFromConfig(slot.profile.config, slot.id, slot.name)
        val invalid = listOf(
            draft.copy(name = " "),
            draft.copy(name = "../outside"),
            draft.copy(name = "x".repeat(65)),
            draft.copy(slotId = UUID.randomUUID().toString()),
        )

        invalid.forEach { assertNull(editDesktopWarpProfile(slot, it)) }
    }

    private fun slot(): DesktopWarpProfileSlot {
        val profile = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1
                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 10.20.0.0/16
                Endpoint = 198.51.100.1:2408
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        }
        return DesktopWarpProfileSlot(UUID.randomUUID().toString(), "Imported", profile)
    }
}
