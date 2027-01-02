package ru.ozero.corebackup

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException
import ru.ozero.enginescore.settings.SettingsKeys
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertFailsWith

class AppBackupLocaleCommitTest {
    @Test
    fun absentLanguageAndFailedGeneralSettingsWriteDoNotChangeThePlatformLanguage() = runTest {
        val fixture = AppBackupManagerFixture()
        val applied = mutableListOf<String>()
        fun manager(store: DataStore<Preferences>) = AppBackupManager(
            store, fixture.warpStore, fixture.urnStore, fixture.splitDao,
            onLocaleRestored = applied::add,
        )
        val empty = fixture.makeMinimalBackup()
        val general = setOf(BackupCategory.GENERAL_SETTINGS)
        manager(fixture.ozeroDs).import(empty, general)
        val readOnly = object : DataStore<Preferences> by fixture.ozeroDs {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw IOException("read only")
        }
        val requested = empty.copy(settings = empty.settings.copy(uiLocaleTag = "ar"))
        assertFailsWith<IOException> { manager(readOnly).import(requested, general) }
        assertEquals(emptyList(), applied)
    }

    @Test
    fun platformOrReceiptReadFailureDoesNotSkipOtherSelectedCategoriesOrReportSuccess() = runTest {
        for (failure in listOf(IOException("read failed"), SecurityException("platform rejected locale"))) {
            val fixture = AppBackupManagerFixture()
            val categories = setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.WARP)
            fixture.warpStore.slots.value = listOf(fixture.sampleWarpSlot)
            val exported = fixture.manager.export(categories)
            val requested = exported.copy(settings = exported.settings.copy(uiLocaleTag = "ar"))
            fixture.warpStore.slots.value = emptyList()
            val manager = AppBackupManager(
                fixture.ozeroDs, fixture.warpStore, fixture.urnStore, fixture.splitDao,
                onLocaleRestored = { throw failure },
            )
            val result = runCatching { manager.import(requested, categories) }
            assertSame(failure, result.exceptionOrNull())
            assertEquals("ar", fixture.ozeroDs.data.first()[SettingsKeys.UI_LOCALE_TAG])
            assertEquals(listOf(fixture.sampleWarpSlot), fixture.warpStore.slots.value)
        }
    }
}
