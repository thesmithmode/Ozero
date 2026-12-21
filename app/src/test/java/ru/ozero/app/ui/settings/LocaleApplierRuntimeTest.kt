package ru.ozero.app.ui.settings

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LocaleApplierRuntimeTest {
    @After
    fun resetLocale() {
        LocaleApplier.apply(null)
    }

    @Test
    fun languageTagsAndSystemLocaleCanBeAppliedInSequence() {
        LocaleApplier.apply("zh-CN")
        assertEquals("zh-CN", AppCompatDelegate.getApplicationLocales().toLanguageTags())

        LocaleApplier.apply("  ")
        assertTrue(AppCompatDelegate.getApplicationLocales().isEmpty)

        LocaleApplier.apply("en")
        assertEquals("en", AppCompatDelegate.getApplicationLocales().toLanguageTags())

        LocaleApplier.apply(null)
        assertTrue(AppCompatDelegate.getApplicationLocales().isEmpty)
    }
}
