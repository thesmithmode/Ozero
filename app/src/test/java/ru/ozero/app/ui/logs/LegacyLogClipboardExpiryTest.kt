package ru.ozero.app.ui.logs

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LegacyLogClipboardExpiryTest {
    @Test
    @Config(sdk = [24, 34])
    fun copyingTheSameLogsAgainRestartsTheirMinuteWithoutClearingAnIdenticalExternalClip() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
        val clock = shadowOf(Looper.getMainLooper())
        copyToClipboard(app, "session", "same")
        clock.idleFor(30, TimeUnit.SECONDS)
        copyToClipboard(app, "session", "same")
        clock.idleFor(30, TimeUnit.SECONDS)
        assertEquals("same", clipboard.primaryClip?.getItemAt(0)?.text)
        clock.idleFor(30, TimeUnit.SECONDS)
        val clearedText = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) "" else null
        assertEquals(clearedText, clipboard.primaryClip?.getItemAt(0)?.text)

        copyToClipboard(app, "session", "same")
        clipboard.setPrimaryClip(ClipData.newPlainText("session", "same"))
        clock.idleFor(60, TimeUnit.SECONDS)
        assertEquals("same", clipboard.primaryClip?.getItemAt(0)?.text)
    }

    @Test
    fun overlappingExportsExpireIndependentlyAndClearWithEmptyClipOnNougat() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
        val clock = shadowOf(Looper.getMainLooper())
        copyToClipboard(app, "session", "first")
        clock.idleFor(30, TimeUnit.SECONDS)
        copyToClipboard(app, "session", "second")
        clock.idleFor(30, TimeUnit.SECONDS)
        val active = checkNotNull(clipboard.primaryClip)
        assertEquals("second", active.getItemAt(0).text)
        assertTrue(checkNotNull(active.description.extras).getBoolean("android.content.extra.IS_SENSITIVE"))
        clock.idleFor(30, TimeUnit.SECONDS)
        val cleared = checkNotNull(clipboard.primaryClip)
        assertEquals("", cleared.description.label)
        assertEquals("", cleared.getItemAt(0).text)
        copyToClipboard(app, "session", "third")
        clipboard.setPrimaryClip(ClipData.newPlainText("external", "third"))
        clock.idleFor(60, TimeUnit.SECONDS)
        assertEquals("external", clipboard.primaryClip?.description?.label)
        assertEquals("third", clipboard.primaryClip?.getItemAt(0)?.text)
    }
}
