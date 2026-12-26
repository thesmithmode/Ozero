package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.BackupCipher
import ru.ozero.corebackup.BackupWarpSerializer
import org.json.JSONObject
import org.json.JSONArray
import ru.ozero.corebackup.BackupWarpSlot
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class AndroidWarpTransferBoundaryTest {
    @TempDir
    lateinit var directory: Path

    private val original = DesktopBackupData(DesktopUserPreferences(lastEngineId = WARP_ENGINE_ID), emptyList())

    @Test
    fun `actual Android WARP archive moves active entry to front preserving identity and selection`() {
        val inactive = slot()
        val active = slot("c8f9eeb3-ed34-447a-9737-0b91898dc8cc").copy(name = "Active", isActive = true)
        val data = transfer(inactive, active)
        assertEquals(listOf(active.id, inactive.id), data.warpProfiles.map { it.id })
        assertEquals(listOf(active.name, inactive.name), data.warpProfiles.map { it.name })
        assertEquals(WARP_PROFILE_ID_PREFIX + active.id, data.preferences.selectedServerId)
        assertFalse(data.containsFptnTokenSection)
        assertFalse(data.containsSubscriptionSection)
    }

    @Test
    fun `no active mark preserves original WARP slot order`() {
        val first = slot()
        val second = slot("c8f9eeb3-ed34-447a-9737-0b91898dc8cc")
        val data = transfer(first, second)
        assertEquals(listOf(first.id, second.id), data.warpProfiles.map { it.id })
        assertEquals(WARP_PROFILE_ID_PREFIX + first.id, data.preferences.selectedServerId)
    }

    @Test
    fun `duplicate identity and conflicting active marks reject entire WARP transfer`() {
        val first = slot().copy(isActive = true)
        val second = slot("c8f9eeb3-ed34-447a-9737-0b91898dc8cc").copy(isActive = true)
        assertThrows(IllegalArgumentException::class.java) { transfer(first, second) }
        assertThrows(IllegalArgumentException::class.java) { transfer(first, first.copy(isActive = false)) }
    }

    @Test
    fun `unsafe slot labels malformed identities and config injection reject whole archive`() {
        val first = slot()
        val invalid = listOf(
            first.copy(id = "invalid"),
            first.copy(name = "bad\nname"),
            first.copy(peerEndpoint = "198.51.100.11:2408\nAllowedIPs = 0.0.0.0/0"),
            first.copy(interfaceAddressV4 = "10.64.0.2/32#changed"),
            first.copy(dnsServers = listOf("1.1.1.1\nMTU=1500")),
        )
        for ((index, candidate) in invalid.withIndex()) {
            assertThrows(IllegalArgumentException::class.java, { transfer(candidate) }, "candidate $index")
        }
    }

    @Test
    fun `uppercase UUID normalizes before persisted identity and case aliases cannot duplicate a slot`() {
        val lower = slot()
        val upper = lower.copy(id = lower.id.uppercase(java.util.Locale.ROOT))
        val data = transfer(upper)
        assertEquals(lower.id, data.warpProfiles.single().id)
        assertEquals(WARP_PROFILE_ID_PREFIX + lower.id, data.preferences.selectedServerId)
        val store = DesktopWarpProfileStore(directory.resolve("warp.json"))
        store.save(data.warpProfiles)
        assertEquals(lower.id, store.load().single().id)
        assertThrows(IllegalArgumentException::class.java) { transfer(lower, upper) }
    }

    @Test
    fun `valid key pairs support IPv4 only IPv6 only and dual stack imports`() {
        val dual = slot()
        val ipv4 = dual.copy(interfaceAddressV6 = "")
        val ipv6 = dual.copy(interfaceAddressV4 = "", peerEndpoint = "[2001:db8::10]:2408")
        for (candidate in listOf(dual, ipv4, ipv6)) {
            val config = transfer(candidate).warpProfiles.single().profile.config
            assertEquals(candidate.interfaceAddressV4, config.interfaceAddressV4)
            assertEquals(candidate.interfaceAddressV6, config.interfaceAddressV6)
            assertEquals(candidate.peerEndpoint, config.peerEndpoint)
            assertEquals(candidate.privateKey, config.privateKey)
            assertEquals(candidate.peerPublicKey, config.peerPublicKey)
        }
    }

    @Test
    fun `Android metadata survives transfer and private store without entering runtime configuration`() {
        val source = slot().copy(accountLicense = "license-fixture")
        val imported = transfer(source).warpProfiles.single()
        val store = DesktopWarpProfileStore(directory.resolve("android-warp.json"))
        store.save(listOf(imported))
        val restored = store.load().single().profile
        assertTrue(restored.config.publicKey == source.publicKey)
        assertTrue(restored.config.accountLicense == source.accountLicense)
        assertFalse(restored.runtimeConfig().contains(source.publicKey))
        assertFalse(restored.runtimeConfig().contains(source.accountLicense))
        assertThrows(IllegalArgumentException::class.java) { transfer(source.copy(accountLicense = "bad\n")) }
    }

    @Test
    fun `invalid native private or peer key cannot produce a ready looking imported profile`() {
        val good = slot()
        val invalidKeys = listOf(
            "", "invalid", "AAAA", good.privateKey.dropLast(1), good.privateKey + "=",
            "!".repeat(43) + "=", java.util.Base64.getEncoder().encodeToString(ByteArray(31)),
        )
        for ((index, key) in invalidKeys.withIndex()) {
            assertThrows(
                IllegalArgumentException::class.java, { transfer(good.copy(privateKey = key)) },
                "private key format $index"
            )
            assertThrows(
                IllegalArgumentException::class.java, { transfer(good.copy(peerPublicKey = key)) },
                "peer key format $index"
            )
        }
    }

    private fun transfer(vararg slots: BackupWarpSlot): DesktopBackupData =
        AndroidConnectionBackup.decode(
            BackupCipher.encrypt(
                JSONObject().put("version", AppBackupData.CURRENT_VERSION)
                    .put("warpSlots", JSONArray(slots.map(BackupWarpSerializer::toJson)))
                    .toString().toByteArray(),
            ),
            original,
            setOf(BackupCategory.CORE),
        ).data

    private fun slot(id: String = "27cfc399-6190-4d17-8a74-89044d633386") = BackupWarpSlot(
        id = id,
        name = "Fixture WARP",
        isActive = false,
        privateKey = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
        publicKey = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=",
        peerPublicKey = "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=",
        peerEndpoint = "198.51.100.11:2408",
        interfaceAddressV4 = "10.64.0.2/32",
        interfaceAddressV6 = "fd00::2/128",
        accountLicense = "",
        mtu = 1280,
        dnsServers = listOf("1.1.1.1"),
        keepaliveSeconds = 25,
        awgJc = 5,
        awgJmin = 100,
        awgJmax = 200,
        awgS1 = 0,
        awgS2 = 0,
        awgH1 = 1,
        awgH2 = 2,
        awgH3 = 3,
        awgH4 = 4,
    )
}
