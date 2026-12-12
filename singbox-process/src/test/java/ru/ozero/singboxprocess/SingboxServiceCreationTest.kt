package ru.ozero.singboxprocess

import android.os.Process
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.verify
import io.nekohasekai.libbox.Libbox
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.singboxcore.Libsingboxgojni

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SingboxServiceCreationTest {
    @Test
    fun `service recreation reuses libbox setup and exposes an idle process`() {
        mockkObject(Libsingboxgojni) {
            every { Libsingboxgojni.loadOnce() } returns Unit
            repeat(2) {
                val controller = Robolectric.buildService(SingboxEngineService::class.java).create()
                try {
                    val service = controller.get()
                    val directory = File(service.applicationContext.filesDir, "singbox")
                    assertTrue(File(directory, "tmp").isDirectory)
                    val options = Libbox.setups.single()
                    assertEquals(directory.absolutePath, options.basePath)
                    assertEquals(options.basePath, options.workingPath)
                    assertEquals(File(directory, "tmp").absolutePath, options.tempPath)
                    val process = ISingboxEngineProcess.Stub.asInterface(service.onBind(null))
                    assertEquals(Process.myPid(), process.processId())
                    assertFalse(process.runtimeRunning())
                } finally {
                    controller.destroy()
                }
            }
            verify(exactly = 2) { Libsingboxgojni.loadOnce() }
        }
    }
}
