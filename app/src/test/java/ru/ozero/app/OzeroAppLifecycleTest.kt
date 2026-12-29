package ru.ozero.app

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.work.WorkManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication
import org.robolectric.util.ReflectionHelpers
import ru.ozero.app.logging.BootDiagnostics
import ru.ozero.app.logging.BootFileLogger
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OzeroAppLifecycleTest {
    private lateinit var originalProcess: String

    @Before
    fun isolateStartup() {
        originalProcess = Application.getProcessName() ?: RuntimeEnvironment.getApplication().packageName
        mockkObject(BootDiagnostics, BootFileLogger, WorkManager.Companion)
        justRun { BootDiagnostics.installUncaughtHandler(any()) }
        justRun { BootDiagnostics.installUncaughtHandler(null) }
        justRun { BootDiagnostics.dumpExitReasons(any()) }
        justRun { BootFileLogger.init(any()) }
        justRun { BootFileLogger.info(any(), any()) }
        justRun { BootFileLogger.warn(any(), any(), any()) }
        justRun { BootFileLogger.error(any(), any(), any()) }
        every { WorkManager.getInstance(any()) } throws IllegalStateException("scheduler unavailable")
    }

    @After
    fun restoreStartup() {
        ShadowApplication.setProcessName(originalProcess)
        unmockkObject(BootDiagnostics, BootFileLogger, WorkManager.Companion)
    }

    @Test
    fun isolatedProcessWithoutStorageSkipsExitHistoryAndMainProcessJobs() = runTest {
        ShadowApplication.setProcessName("ru.ozero.app:engine_gfvpn")
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): File = error("storage unavailable")
        }
        val app = application(context)
        ReflectionHelpers.setField(app, "appScope", this)

        app.onCreate()
        runCurrent()

        verify(exactly = 1) { BootDiagnostics.installUncaughtHandler(null) }
        verify(exactly = 0) { BootDiagnostics.dumpExitReasons(any()) }
        verify(exactly = 0) { app.urnetworkRelayCoordinator.start() }
        coVerify(exactly = 0) { app.firstRunBootstrap.runIfFirstStart() }
        verify(exactly = 0) { WorkManager.getInstance(any()) }
    }

    @Test
    fun failedMainProcessComponentsDoNotPreventOtherStartupAttempts() = runTest {
        ShadowApplication.setProcessName("ru.ozero.app")
        val app = application(RuntimeEnvironment.getApplication())
        ReflectionHelpers.setField(app, "appScope", this)
        coEvery { app.firstRunBootstrap.runIfFirstStart() } throws IllegalStateException()
        coEvery { app.appListProvider.loadApps() } returns emptyList()
        every { app.urnetworkRelayCoordinator.start() } throws IllegalStateException()
        every { app.urnetworkContractStatusObserver.start() } throws IllegalStateException()
        every { app.runtimeConfigRestartCoordinator.start(any()) } throws IllegalStateException()
        coEvery { app.groupSeeder.seedPresetsAutomatically(any()) } throws IllegalStateException()

        app.onCreate()
        runCurrent()

        verify(exactly = 1) { BootDiagnostics.dumpExitReasons(any()) }
        coVerify(exactly = 1) { app.appListProvider.loadApps() }
        verify(exactly = 1) { BootFileLogger.error("OzeroApp", "AppLogger.attach failed", any()) }
        listOf(
            "firstRunBootstrap.runIfFirstStart",
            "urnetworkRelayCoordinator.start",
            "urnetworkContractStatusObserver.start",
            "runtimeConfigRestartCoordinator.start",
            "groupSeeder.seedPresets",
            "SubscriptionUpdateWorker.schedule",
        ).forEach { operation ->
            verify(exactly = 1) { BootFileLogger.warn("OzeroApp", "$operation failed", any()) }
        }
        verify(exactly = 1) { WorkManager.getInstance(app) }
    }

    private fun application(context: Context): OzeroApp {
        val app = OzeroApp()
        ReflectionHelpers.setField(app, "injected", true)
        app.firstRunBootstrap = mockk()
        app.appListProvider = mockk()
        app.urnetworkRelayCoordinator = mockk()
        app.urnetworkContractStatusObserver = mockk()
        app.runtimeConfigRestartCoordinator = mockk()
        app.groupSeeder = mockk()
        ReflectionHelpers.callInstanceMethod<Unit>(
            app,
            "attachBaseContext",
            ReflectionHelpers.ClassParameter.from(Context::class.java, context),
        )
        return app
    }
}
