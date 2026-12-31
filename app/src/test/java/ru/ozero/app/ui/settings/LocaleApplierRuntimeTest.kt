package ru.ozero.app.ui.settings

import android.app.Application
import android.content.res.Resources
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

    @Test
    @Config(qualifiers = "fa-rIR")
    @LooperMode(LooperMode.Mode.PAUSED)
    fun unsupportedRtlSystemLanguageKeepsItsDirectionAfterReturningToSystem() {
        assertTrue("fa" !in LocaleApplier.SUPPORTED_TAGS)
        // AppCompat reads the application resources as the system locale below API 33.
        // Robolectric 4.13 shares its application and activity contexts by default.
        val activityContextsProperty = "robolectric.createActivityContexts"
        val previousValue = System.getProperty(activityContextsProperty)
        System.setProperty(activityContextsProperty, "true")
        try {
            LocaleApplier.apply(null)
            val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
            try {
                fun assertDirection(language: String, direction: Int) {
                    val configuration = controller.get().resources.configuration
                    assertEquals(language, configuration.locales[0].toLanguageTag())
                    assertEquals(direction, configuration.layoutDirection)
                }

                fun assertSystemLocaleUnchanged() {
                    val system = Resources.getSystem().configuration
                    val application = controller.get().application.resources.configuration
                    assertEquals("fa-IR", system.locales[0].toLanguageTag())
                    assertEquals(View.LAYOUT_DIRECTION_RTL, system.layoutDirection)
                    assertEquals("fa-IR", application.locales[0].toLanguageTag())
                    assertEquals(View.LAYOUT_DIRECTION_RTL, application.layoutDirection)
                }

                assertTrue(AppCompatDelegate.getApplicationLocales().isEmpty)
                assertSystemLocaleUnchanged()
                assertDirection("fa-IR", View.LAYOUT_DIRECTION_RTL)

                LocaleApplier.apply("en")
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("en", AppCompatDelegate.getApplicationLocales().toLanguageTags())
                assertSystemLocaleUnchanged()
                assertDirection("en", View.LAYOUT_DIRECTION_LTR)

                LocaleApplier.apply(null)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(AppCompatDelegate.getApplicationLocales().isEmpty)
                assertSystemLocaleUnchanged()
                assertDirection("fa-IR", View.LAYOUT_DIRECTION_RTL)
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            if (previousValue == null) {
                System.clearProperty(activityContextsProperty)
            } else {
                System.setProperty(activityContextsProperty, previousValue)
            }
        }
    }
}
