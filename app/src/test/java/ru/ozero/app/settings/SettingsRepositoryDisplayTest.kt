package ru.ozero.app.settings

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.SettingsKeys
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryDisplayTest : SettingsRepositoryFixture() {
    @Test
    fun `uiLocaleTag default null`() = runTest {
        assertNull(repository.settings.first().uiLocaleTag)
    }

    @Test
    fun `setUiLocaleTag persists tag`() = runTest {
        repository.setUiLocaleTag("ru")
        assertEquals("ru", repository.settings.first().uiLocaleTag)
        repository.setUiLocaleTag("zh-CN")
        assertEquals("zh-CN", repository.settings.first().uiLocaleTag)
    }

    @Test
    fun `setUiLocaleTag null clears`() = runTest {
        repository.setUiLocaleTag("en")
        repository.setUiLocaleTag(null)
        assertNull(repository.settings.first().uiLocaleTag)
    }

    @Test
    fun `setUiLocaleTag blank clears`() = runTest {
        repository.setUiLocaleTag("en")
        repository.setUiLocaleTag("   ")
        assertNull(repository.settings.first().uiLocaleTag)
    }

    @Test
    fun `appMode default is SIMPLE`() = runTest {
        assertEquals(AppMode.SIMPLE, repository.settings.first().appMode)
    }

    @Test
    fun `setAppMode persists EXPERT and round-trips back to SIMPLE`() = runTest {
        repository.setAppMode(AppMode.EXPERT)
        assertEquals(AppMode.EXPERT, repository.settings.first().appMode)

        repository.setAppMode(AppMode.SIMPLE)
        assertEquals(AppMode.SIMPLE, repository.settings.first().appMode)
    }

    @Test
    fun `unknown app mode in DataStore falls back to SIMPLE`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.APP_MODE] = "UNKNOWN_MODE"
        }
        assertEquals(AppMode.SIMPLE, repository.settings.first().appMode)
    }

    @Test
    fun `alwaysOnBannerDismissed false by default`() = runTest {
        assertFalse(repository.settings.first().alwaysOnBannerDismissed)
    }

    @Test
    fun `setAlwaysOnBannerDismissed persists toggle`() = runTest {
        repository.setAlwaysOnBannerDismissed(true)
        assertTrue(repository.settings.first().alwaysOnBannerDismissed)

        repository.setAlwaysOnBannerDismissed(false)
        assertFalse(repository.settings.first().alwaysOnBannerDismissed)
    }

    @Test
    fun `alwaysOnBannerDismissed reads from DataStore key directly`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.ALWAYS_ON_BANNER_DISMISSED] = true
        }
        assertTrue(repository.settings.first().alwaysOnBannerDismissed)
    }
}
