package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginebyedpi.ByeDpiUiArgsBuilder
import ru.ozero.enginescore.settings.ByeDpiUiSettings

@OptIn(ExperimentalTestApi::class)
internal class DesktopByeDpiPackageUiSmokeTest {
    @TempDir
    lateinit var directory: Path

    private val smoke by lazy { ByeDpiPackageUiSmoke(directory.toString()) { throw it } }
    private val rendered get() = directory.resolve("rendered")
    private val failed get() = directory.resolve("compose-failed")

    @Test
    fun `the real constrained settings screen publishes just one marker across scroll frames`() {
        runComposeUiTest {
            setContent { OzeroDesktopTheme { smoke.ByeDpiPackageUiSmokeContent() } }
            onRoot().captureToImage()
            assertEquals("rendered", Files.readString(rendered))
            onNodeWithText("Подключить ByeDPI").performScrollTo().assertIsDisplayed()
            onRoot().captureToImage()
            smoke.verifyRendered()
        }
        assertEquals("rendered", Files.readString(rendered))
        assertFalse(Files.exists(failed))
        val runtime = JSONObject(Files.readString(directory.resolve("fresh-byedpi-runtime.json")))
        assertEquals(
            ByeDpiUiArgsBuilder.buildArgsOnly(ByeDpiUiSettings.DEFAULT).joinToString(" "),
            runtime.getString("args"),
        )
        assertEquals(0, runtime.getInt("socksPort"))
        assertFalse(Files.exists(directory.resolve("fresh-byedpi-settings.json")))
    }

    @Test
    fun `closing before a frame cannot reuse an old success marker`() {
        Files.writeString(rendered, "stale")
        val failure = assertThrows(IllegalStateException::class.java) { smoke.verifyRendered() }
        assertTrue(failure.message.orEmpty().contains("did not complete a Compose frame"))
        assertEquals("stale", Files.readString(rendered))
        assertEquals("compose-failed", Files.readString(failed))
    }

    @Test
    fun `a vanished marker after the frame is a failed smoke`() {
        smoke.recordFrame()
        Files.delete(rendered)
        assertThrows(IllegalStateException::class.java) { smoke.verifyRendered() }
        assertEquals("compose-failed", Files.readString(failed))
    }

    @Test
    fun `existing profile cannot masquerade as a fresh installation`() {
        val profile = directory.resolve("fresh-byedpi-settings.json")
        Files.writeString(profile, "existing")
        assertThrows(IllegalStateException::class.java) { smoke.recordFrame() }
        assertEquals("existing", Files.readString(profile))
        assertFalse(Files.exists(rendered))
        assertEquals("compose-failed", Files.readString(failed))
    }

    @Test
    fun `colliding markers are preserved and both publication failures are reported`() {
        Files.writeString(rendered, "old success")
        Files.writeString(failed, "old failure")
        val error = assertThrows(FileAlreadyExistsException::class.java) { smoke.recordFrame() }
        assertTrue(error.suppressed.single() is FileAlreadyExistsException)
        assertEquals("old success", Files.readString(rendered))
        assertEquals("old failure", Files.readString(failed))
    }
}
