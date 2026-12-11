package ru.ozero.app.ui.launcher

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.settings.UserFlagsRepository
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BatteryGuardMatrixTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setMainDispatcher() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun `not whitelisted first run marks the prompt and launches package-specific settings intent`() =
        runTest(dispatcher) {
            val activity = activityWithPowerService()
            val powerManager = mockk<PowerManager>()
            every { powerManager.isIgnoringBatteryOptimizations(activity.packageName) } returns false
            activity.testPowerManager = powerManager
            val flags = flags(alreadyShown = false)
            val launcher = mockk<ActivityResultLauncher<Intent>>(relaxed = true)
            val guard = BatteryGuard(activity, flags, launcher)

            guard.maybeShowPrompt()
            runCurrent()

            coVerify(exactly = 1) { flags.markBatteryPromptShown() }
            verify {
                launcher.launch(
                    match {
                        it.action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS &&
                            it.data == Uri.parse("package:${activity.packageName}")
                    }
                )
            }
        }

    @Test
    fun `already shown and already whitelisted states skip prompt`() = runTest(dispatcher) {
        val cases = listOf(
            BatteryCase(isIgnoring = false, alreadyShown = true),
            BatteryCase(isIgnoring = true, alreadyShown = false),
            BatteryCase(isIgnoring = true, alreadyShown = true),
        )
        cases.forEach { case ->
            val activity = activityWithPowerService()
            val powerManager = mockk<PowerManager>()
            every { powerManager.isIgnoringBatteryOptimizations(activity.packageName) } returns case.isIgnoring
            activity.testPowerManager = powerManager
            val flags = flags(alreadyShown = case.alreadyShown)
            val launcher = mockk<ActivityResultLauncher<Intent>>(relaxed = true)

            BatteryGuard(activity, flags, launcher).maybeShowPrompt()
            runCurrent()

            coVerify(exactly = 0) { flags.markBatteryPromptShown() }
            verify(exactly = 0) { launcher.launch(any()) }
        }
    }

    @Test
    fun `missing power service exits without reading or updating user flags`() = runTest(dispatcher) {
        val activity = activityWithoutPowerService()
        val flags = mockk<UserFlagsRepository>(relaxed = true)
        val launcher = mockk<ActivityResultLauncher<Intent>>(relaxed = true)

        BatteryGuard(activity, flags, launcher).maybeShowPrompt()
        runCurrent()

        coVerify(exactly = 0) { flags.isBatteryPromptShown() }
        coVerify(exactly = 0) { flags.markBatteryPromptShown() }
        verify(exactly = 0) { launcher.launch(any()) }
    }

    @Test
    fun `launcher exception is contained after the prompt is marked`() = runTest(dispatcher) {
        val activity = activityWithPowerService()
        val powerManager = mockk<PowerManager>()
        every { powerManager.isIgnoringBatteryOptimizations(activity.packageName) } returns false
        activity.testPowerManager = powerManager
        val flags = flags(alreadyShown = false)
        val launcher = mockk<ActivityResultLauncher<Intent>>(relaxed = true)
        val attempts = AtomicInteger()
        every { launcher.launch(any()) } answers {
            attempts.incrementAndGet()
            throw IllegalStateException("fixture launch failure")
        }

        BatteryGuard(activity, flags, launcher).maybeShowPrompt()
        runCurrent()

        coVerify(exactly = 1) { flags.markBatteryPromptShown() }
        verify(exactly = 1) { launcher.launch(any()) }
        assertEquals(1, attempts.get())
    }

    private fun flags(alreadyShown: Boolean): UserFlagsRepository = mockk(relaxed = true) {
        coEvery { isBatteryPromptShown() } returns alreadyShown
        coEvery { markBatteryPromptShown() } just runs
    }

    private fun activityWithPowerService(): BatteryGuardTestActivity =
        Robolectric.buildActivity(BatteryGuardTestActivity::class.java)
            .setup()
            .get()
            .apply { powerServiceAvailable = true }

    private fun activityWithoutPowerService(): BatteryGuardTestActivity =
        Robolectric.buildActivity(BatteryGuardTestActivity::class.java)
            .setup()
            .get()
            .apply { powerServiceAvailable = false }

    private data class BatteryCase(val isIgnoring: Boolean, val alreadyShown: Boolean)

    private class BatteryGuardTestActivity : ComponentActivity() {
        var powerServiceAvailable: Boolean = false
        var testPowerManager: PowerManager? = null

        override fun getSystemService(name: String): Any? = when {
            name != Context.POWER_SERVICE -> super.getSystemService(name)
            powerServiceAvailable -> testPowerManager
            else -> null
        }
    }
}
