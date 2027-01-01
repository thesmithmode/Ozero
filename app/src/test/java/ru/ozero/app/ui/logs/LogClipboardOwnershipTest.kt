package ru.ozero.app.ui.logs

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Looper
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LogClipboardOwnershipTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val clipboard get() = checkNotNull(app.getSystemService(ClipboardManager::class.java))

    @Test
    fun relabelledCopyBelongsToTheNewOwnerEvenIfTheTextIsUnchanged() {
        val kept = afterExpiry(ClipData.newPlainText("notes", "original"))
        assertEquals("notes", kept.description.label)
        assertEquals("original", kept.getItemAt(0).text)
    }

    @Test
    fun editingThePayloadInvalidatesThePendingClear() {
        val kept = afterExpiry(ClipData.newPlainText("session", "edited"))
        assertEquals("session", kept.description.label)
        assertEquals("edited", kept.getItemAt(0).text)
    }

    @Test
    fun addingAnItemToTheExportPreservesBothItems() {
        val combined = ClipData.newPlainText("session", "original")
        combined.addItem(ClipData.Item("unrelated"))
        val kept = afterExpiry(combined)
        assertEquals(2, kept.itemCount)
        assertEquals("original", kept.getItemAt(0).text)
        assertEquals("unrelated", kept.getItemAt(1).text)
    }

    @Test
    fun uriReplacementWithoutTextSurvivesExpiry() {
        val uri = Uri.parse("content://example.invalid/notes/42")
        val kept = afterExpiry(ClipData.newRawUri("session", uri))
        assertNull(kept.getItemAt(0).text)
        assertEquals(uri, kept.getItemAt(0).uri)
    }

    private fun afterExpiry(replacement: ClipData): ClipData {
        copyToClipboard(app, "session", "original")
        val original = checkNotNull(clipboard.primaryClip)
        replacement.description.extras = PersistableBundle(checkNotNull(original.description.extras))
        clipboard.setPrimaryClip(replacement)
        shadowOf(Looper.getMainLooper()).idleFor(61, TimeUnit.SECONDS)
        return checkNotNull(clipboard.primaryClip)
    }
}
