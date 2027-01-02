package ru.ozero.app.vpn

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class SingboxFingerprintRecoverySequenceTest {
    @Test
    fun `subscription refresh preserves runtime fingerprint until a network field changes`() {
        val selected = mutablePreferencesOf(SingboxProbeService.SELECTED_PROFILE_KEY to 10L)
        val original = profile(10, blob("Original", 443))
        val refreshed = original.copy(name = "Renamed", beanBlob = blob("Renamed", 443), latencyMs = 50)
        val changedPort = refreshed.copy(beanBlob = blob("Renamed", 8443))

        val before = singboxRuntimeFingerprint(selected, listOf(original), emptyList())
        val afterRefresh = singboxRuntimeFingerprint(selected, listOf(refreshed), emptyList())
        assertEquals(before, afterRefresh)
        assertNotEquals(afterRefresh, singboxRuntimeFingerprint(selected, listOf(changedPort), emptyList()))
        assertEquals(before, singboxRuntimeFingerprint(selected, listOf(original), emptyList()))
    }

    @Test
    fun `corrupted and restored subscription rows are reflected in auto and selected chain modes`() = runTest {
        val selected = mutablePreferencesOf(SingboxProbeService.SELECTED_PROFILE_KEY to 10L)
        val automatic = mutablePreferencesOf(SingboxProbeService.SELECTED_PROFILE_KEY to SingboxEngine.SELECTED_AUTO)
        val first = profile(10, blob("First", 443))
        val second = profile(20, blob("Second", 8443))
        val corrupt = second.copy(beanBlob = byteArrayOf(1, 2, 3))
        val steps = listOf(ProxyChainStep(id = 0, profileId = 20, userOrder = 0))
        val valid = listOf(first, second)
        val damaged = listOf(first, corrupt)

        val originalChain = singboxRuntimeFingerprint(selected, valid, steps)
        val damagedChain = singboxRuntimeFingerprint(selected, damaged, steps)
        assertNotEquals(originalChain, damagedChain)
        assertEquals(corrupt.beanBlob.toList(), damagedChain.chainProfiles.single().profile?.beanPayload)
        assertEquals(originalChain, singboxRuntimeFingerprint(selected, valid, steps))

        val originalAuto = singboxRuntimeFingerprint(automatic, valid, steps)
        val damagedAuto = singboxRuntimeFingerprint(automatic, damaged, steps)
        assertEquals(listOf(10L, 20L), originalAuto.autoSelectProfiles.map { it.id })
        assertEquals(listOf(10L), damagedAuto.autoSelectProfiles.map { it.id })
        assertEquals(emptyList(), damagedAuto.chainProfiles)
        assertEquals(originalAuto, singboxRuntimeFingerprint(automatic, valid, steps))

        val missing = singboxRuntimeFingerprint(selected, listOf(first), steps, resolveProfileById = { null })
        assertNull(missing)
        val recovered = singboxRuntimeFingerprint(selected, listOf(first), steps, resolveProfileById = { second })
        assertEquals(originalChain, recovered)
    }

    private fun profile(id: Long, bytes: ByteArray) = ProxyProfile(
        id = id, groupId = 1, name = "Profile $id", beanBlob = bytes,
        protocolType = 0, userOrder = id.toInt(), latencyMs = -1,
    )

    private fun blob(name: String, port: Int) = KryoSerializer.serialize(
        VLESSBean().apply {
            this.name = name
            uuid = "12345678-1234-1234-1234-123456789012"
            serverAddress = "server.example.com"
            serverPort = port
            type = "tcp"
            security = "none"
        },
    )
}
