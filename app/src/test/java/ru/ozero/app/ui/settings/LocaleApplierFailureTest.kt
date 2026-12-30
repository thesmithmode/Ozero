package ru.ozero.app.ui.settings

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.enginescore.PersistentLoggers
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LocaleApplierFailureTest {
    @After
    fun resetLocale() {
        LocaleApplier.apply(null)
    }

    @Test
    fun failedLocaleApplicationIsLoggedAndLaterApplicationCanSucceed() {
        LocaleApplier.apply("en")
        mockkStatic(AppCompatDelegate::class)
        mockkObject(PersistentLoggers)
        try {
            every { AppCompatDelegate.setApplicationLocales(any()) } throws IllegalStateException("unavailable")
            every { PersistentLoggers.warn(any(), any(), any()) } returns Unit

            LocaleApplier.apply("ar")

            verify(exactly = 1) {
                PersistentLoggers.warn("LocaleApplier", "setApplicationLocales failed: unavailable", null)
            }
        } finally {
            unmockkObject(PersistentLoggers)
            unmockkStatic(AppCompatDelegate::class)
        }
        assertEquals("en", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        LocaleApplier.apply("ar")
        assertEquals("ar", AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }
}
