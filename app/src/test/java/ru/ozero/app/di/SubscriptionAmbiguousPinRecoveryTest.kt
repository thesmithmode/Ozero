package ru.ozero.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxPinIdentity
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SubscriptionAmbiguousPinRecoveryTest {
    @Test fun ambiguousReplacementIsNotSelectedUntilIdentityBecomesUnique() = runBlocking {
        val blob = KryoSerializer.serialize(
            TrojanBean().apply {
                serverAddress = "server.invalid"
                serverPort = 443
                password = "synthetic-fixture"
            },
        )
        val first = ProxyProfile(id = 12L, groupId = 1L, name = "first", protocolType = 2, beanBlob = blob)
        val duplicate = first.copy(id = 13L, name = "duplicate")
        val identity = requireNotNull(first.singboxPinIdentity())
        val prefs = MemoryStore(
            mutablePreferencesOf(
                SingboxProbeService.SELECTED_PROFILE_KEY to 11L,
                SINGBOX_PINNED_PROFILE_KEY to 11L,
                SINGBOX_PIN_IDENTITY_KEY to identity,
                SingboxProbeService.BEAN_KEY to byteArrayOf(9),
            ),
        )
        val dao = mockk<ProxyProfileDao>()
        var matches = listOf(first, duplicate)
        coEvery { dao.getById(11L) } returns null
        coEvery { dao.getByGroupId(1L) } answers { matches }

        reconcileSubscriptionSelection(prefs, dao)
        assertEquals(11L, prefs.data.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(11L, prefs.data.value[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(identity, prefs.data.value[SINGBOX_PIN_IDENTITY_KEY])
        assertNull(prefs.data.value[SingboxProbeService.BEAN_KEY])

        matches = listOf(first)
        reconcileSubscriptionSelection(prefs, dao)
        assertEquals(12L, prefs.data.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(12L, prefs.data.value[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(identity, prefs.data.value[SINGBOX_PIN_IDENTITY_KEY])
        assertContentEquals(blob, prefs.data.value[SingboxProbeService.BEAN_KEY])
    }

    private class MemoryStore(initial: Preferences) : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }
}
