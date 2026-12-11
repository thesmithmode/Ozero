package ru.ozero.app.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.BootReceiver
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BootReceiverAutoStartGatewayTest {

    @After
    fun clearAutoStartPreference() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        BootReceiver.prefs(context).edit().clear().commit()
    }

    @Test
    fun `enabling auto start persists true through boot receiver preferences`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val gateway = BootReceiverAutoStartGateway(context)
        BootReceiver.prefs(context).edit().clear().commit()

        gateway.setAutoStart(true)

        assertEquals(true, BootReceiver.prefs(context).getBoolean("auto_start_on_boot", false))
    }

    @Test
    fun `disabling auto start persists false through boot receiver preferences`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val gateway = BootReceiverAutoStartGateway(context)
        BootReceiver.setAutoStart(context, true)

        gateway.setAutoStart(false)

        assertEquals(false, BootReceiver.prefs(context).getBoolean("auto_start_on_boot", true))
    }
}
