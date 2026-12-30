package ru.ozero.app.ui.settings

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import ru.ozero.app.R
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

    @Test
    @Config(qualifiers = "en")
    @LooperMode(LooperMode.Mode.PAUSED)
    fun applyingSystemArabicAndEnglishUpdatesActivityResourcesAndDirection() {
        LocaleApplier.apply(null)
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        try {
            fun assertActivityLanguage(label: String, direction: Int) {
                val resources = controller.get().resources
                assertEquals(label, resources.getString(R.string.settings_language_title))
                assertEquals(direction, resources.configuration.layoutDirection)
            }

            assertTrue(AppCompatDelegate.getApplicationLocales().isEmpty)
            assertActivityLanguage("Language", View.LAYOUT_DIRECTION_LTR)

            LocaleApplier.apply("ar")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("ar", AppCompatDelegate.getApplicationLocales().toLanguageTags())
            assertActivityLanguage("اللغة", View.LAYOUT_DIRECTION_RTL)

            LocaleApplier.apply("en")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("en", AppCompatDelegate.getApplicationLocales().toLanguageTags())
            assertActivityLanguage("Language", View.LAYOUT_DIRECTION_LTR)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
