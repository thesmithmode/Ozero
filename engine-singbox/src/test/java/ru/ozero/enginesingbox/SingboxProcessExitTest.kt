package ru.ozero.enginesingbox

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SingboxProcessExitTest {
    @get:Rule
    val directory = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val manager = mockk<ActivityManager>()
    private val process = mockk<ISingboxEngineProcess>(relaxed = true)
    private val binder = mockk<IBinder>()
    private val recipient = slot<IBinder.DeathRecipient>()
    private val previous = PersistentLoggers.instance
    private val exits = LinkedBlockingQueue<String>()
    private val engine = SingboxEngine(context, mockk(), mockk(), mockk())
    private val pid = 371
    private val packageName = "ru.ozero.test"

    @Before
    fun bind() {
        every { context.packageName } returns packageName
        every { context.filesDir } returns directory.root
        every { context.getSystemService(ActivityManager::class.java) } returns manager
        every { binder.queryLocalInterface(any()) } returns process
        every { binder.linkToDeath(capture(recipient), 0) } returns Unit
        every { process.processId() } returns pid
        every { process.runtimeRunning() } returns true
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            secondArg<ServiceConnection>().onServiceConnected(ComponentName(packageName, "service"), binder)
            true
        }
        val logger = mockk<PersistentLogger>(relaxed = true)
        every { logger.warn(any(), any(), any()) } answers {
            val message = secondArg<String>()
            if (message.startsWith("engine process exit ")) exits.add(message)
            Unit
        }
        PersistentLoggers.instance = logger
        val root = File(directory.root, "singbox")
        SingboxRuntimeCheckpointStore.record(root, "active owner", pid = pid)
        SingboxRuntimeCheckpointStore.record(root, "other owner", pid = pid + 1)
    }

    @After
    fun release() {
        try {
            runBlocking { engine.stop() }
        } finally {
            PersistentLoggers.instance = previous
        }
    }

    private fun loseProcess() = runBlocking {
        val blob = KryoSerializer.serialize(
            VLESSBean().apply {
                uuid = "12345678-1234-1234-1234-123456789abc"
                serverAddress = "node.example"
                serverPort = 443
                type = "tcp"
                security = "none"
            },
        )
        val config = EngineConfig.Singbox(blob, SingboxEngine.PROTOCOL_VLESS, proxyMode = true)
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        recipient.captured.binderDied()
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
    }

    private fun diagnostic(): String {
        loseProcess()
        val message = assertNotNull(exits.poll(10, TimeUnit.SECONDS))
        assertTrue("pid=$pid " in message)
        assertTrue("active owner" in message)
        assertFalse("other owner" in message)
        return message
    }

    private fun historyEntry(id: Int) = mockk<ApplicationExitInfo>(relaxed = true) {
        every { pid } returns id
        every { reason } returns ApplicationExitInfo.REASON_CRASH
        every { status } returns 17
    }

    @Test
    fun `delayed process history selects matching PID and sanitizes description and trace`() {
        val other = historyEntry(pid + 1)
        val current = historyEntry(pid)
        every { current.description } returns "failure token=private-value"
        val stream = "trace token=trace-secret".byteInputStream()
        every { current.traceInputStream } returns stream
        every { manager.getHistoricalProcessExitReasons(packageName, 0, 64) } throws
            SecurityException("not ready") andThen listOf(other, current)
        val message = diagnostic()
        assertTrue("status=17" in message)
        assertTrue("description=failure" in message)
        assertTrue("trace=trace" in message)
        assertFalse("private-value" in message)
        assertFalse("trace-secret" in message)
        assertEquals(0, stream.available())
    }

    @Test
    fun `process exit diagnostics omit unlabelled paths and network addresses`() {
        val current = historyEntry(pid)
        every { current.description } returns "failure /data/user/0/private/config node.example 192.0.2.7"
        every { current.traceInputStream } returns
            "trace /sdcard/private/key 2001:db8::1 edge.example".byteInputStream()
        every { manager.getHistoricalProcessExitReasons(packageName, 0, 64) } returns listOf(current)
        SingboxRuntimeCheckpointStore.record(File(directory.root, "singbox"), "file /tmp/user.conf", pid = pid)

        val message = diagnostic()
        assertTrue("reason=${ApplicationExitInfo.REASON_CRASH}" in message)
        assertTrue("status=17" in message)
        listOf(
            "/data/user/0/private/config", "node.example", "192.0.2.7", "/sdcard/private/key",
            "2001:db8::1", "edge.example", "/tmp/user.conf",
        ).forEach { assertFalse(it in message) }
    }

    @Test
    fun `missing and unreadable traces retain the exit status`() {
        val current = historyEntry(pid)
        every { current.description } returns null
        every { current.traceInputStream } returns null andThenThrows IOException("denied")
        every { manager.getHistoricalProcessExitReasons(packageName, 0, 64) } returns listOf(current)
        repeat(2) {
            val message = diagnostic()
            assertTrue("status=17" in message)
            assertTrue("trace= checkpoints=" in message)
        }
    }

    @Test
    fun `unavailable history retries then reports only matching checkpoints`() {
        every { manager.getHistoricalProcessExitReasons(packageName, 0, 64) } returns emptyList()
        assertTrue("reason=unavailable" in diagnostic())
        verify(exactly = 8) { manager.getHistoricalProcessExitReasons(packageName, 0, 64) }
    }
}
