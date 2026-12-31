package ru.ozero.enginesingbox

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import io.mockk.mockk
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxAutomaticDeduplicationTest : SingboxEngineSelectionFixture() {
    @Test
    fun `group changes retry the snapshot and remaining duplicate stays available`() = runTest {
        val first = makeProfile(1L, 1L, "same.example", 443)
        val second = first.copy(id = 2L, groupId = 2L)
        val moved = second.copy(groupId = first.groupId)
        var reads = 0
        val dao = object : ProxyProfileDao by fakeProfileDao(emptyMap()) {
            override fun getAutoCandidatesFlow(limit: Int): Flow<List<ProxyProfile>> = flow {
                emit(if (reads++ == 0) listOf(first, second) else listOf(first, moved))
            }
        }
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = fakeDataStore(prefs),
            profileDao = dao,
            proxyChainDao = fakeProxyChainDao(),
        )

        val config = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))
        assertEquals(4, reads)
        assertEquals(listOf(first.id, moved.id), config.autoSelectProfileIds)

        val remaining = buildEngine(prefs, mapOf(second.groupId to listOf(second)))
        val remainingConfig = assertIs<EngineConfig.Singbox>(remaining.buildManualConfigAwaitingStorage(null))
        assertEquals(listOf(second.id), remainingConfig.autoSelectProfileIds)
        assertTrue(remainingConfig.autoSelectBeanBlobs.single().contentEquals(second.beanBlob))
    }

    @Test
    fun `global auto keeps first equivalent profile and includes distinct configurations beyond duplicates`() =
        runTest {
            val first = makeProfile(1L, 1L, "same.example", 443)
            val duplicateBlob = KryoSerializer.serialize(
                VLESSBean().apply {
                    name = "Different display name"
                    uuid = "12345678-1234-1234-1234-123456789abc"
                    serverAddress = "same.example"
                    serverPort = 443
                    type = "tcp"
                    security = "none"
                },
            )
            val duplicates = (2L..51L).map {
                first.copy(id = it, groupId = 2L, name = "Copy $it", beanBlob = duplicateBlob)
            }
            val otherCredential = VLESSBean().apply {
                uuid = "87654321-4321-4321-4321-cba987654321"
                serverAddress = "same.example"
                serverPort = 443
                type = "tcp"
                security = "none"
            }
            val different = makeProfile(52L, 2L, "same.example", 443).copy(
                beanBlob = KryoSerializer.serialize(otherCredential),
            )
            val engine = buildEngine(
                mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO),
                mapOf(1L to listOf(first), 2L to duplicates + different),
            )

            val config = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))
            assertFalse(first.beanBlob.contentEquals(duplicateBlob))
            assertEquals(listOf(first.id, different.id), config.autoSelectProfileIds)
            assertTrue(config.autoSelectBeanBlobs[0].contentEquals(first.beanBlob))
            assertTrue(config.autoSelectBeanBlobs[1].contentEquals(different.beanBlob))
        }
}
