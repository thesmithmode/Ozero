package ru.ozero.commonvpn

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OzeroNotificationFactoryRuntimeMatrixTest {

    @Test
    fun `build matrix configures persistent low importance VPN notification`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        val factory = OzeroNotificationFactory(context)

        val cases = listOf(
            null to null,
            "Connected" to "Connected",
            "Connected\nsecond detail" to "Connected",
            "\nempty first line" to "",
        )
        cases.forEach { (text, expectedFirstLine) ->
            val notification = factory.build(text)
            val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE)
            assertEquals("Ozero VPN активен", title.toString(), "title for $text")
            assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0, "ongoing for $text")
            assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0, "only once for $text")
            assertTrue(notification.actions.isNullOrEmpty(), "notification must not delegate stop actions")
            assertEquals(android.R.drawable.ic_lock_lock, notification.smallIcon.resId, "icon for $text")
            assertEquals(expectedFirstLine, notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            val expectedBigText = text
            assertEquals(expectedBigText, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
        }

        val channel = manager.getNotificationChannel(OzeroNotificationFactory.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals("Ozero VPN", channel.name.toString())
    }

    @Test
    fun `build attaches immutable launch PendingIntent when package has a launcher`() {
        val application = RuntimeEnvironment.getApplication()
        val packageManager = mockk<PackageManager>()
        every { packageManager.getLaunchIntentForPackage(application.packageName) } returns
            Intent(Intent.ACTION_MAIN).setPackage(application.packageName)
        val context = object : ContextWrapper(application) {
            override fun getPackageManager(): PackageManager = packageManager
        }

        val notification = OzeroNotificationFactory(context).build()
        val pendingIntent = notification.contentIntent

        assertNotNull(pendingIntent)
        val flags = shadowOf(pendingIntent).flags
        assertTrue(flags and android.app.PendingIntent.FLAG_IMMUTABLE != 0)
        assertTrue(flags and android.app.PendingIntent.FLAG_UPDATE_CURRENT != 0)
    }

    @Test
    fun `build remains usable when notification manager is unavailable`() {
        val context = ContextWithoutNotificationManager(RuntimeEnvironment.getApplication())

        val notification = OzeroNotificationFactory(context).build("Connected")

        assertEquals("Ozero VPN активен", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull(context.getSystemService(NotificationManager::class.java))
    }

    @Test
    @Config(sdk = [24])
    fun `build uses the legacy notification builder before channels exist`() {
        val context = RuntimeEnvironment.getApplication()
        val notification = OzeroNotificationFactory(context).build("Legacy\nDetails")

        assertEquals("Ozero VPN активен", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Legacy", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Legacy\nDetails", notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }

    @Test
    @Config(sdk = [24])
    fun `legacy foreground notification stays tappable when the first statistics arrive`() {
        val context = RuntimeEnvironment.getApplication()
        val launcher = ComponentName(context, NotificationLauncher::class.java)
        val packageManager = shadowOf(context.packageManager)
        packageManager.addActivityIfNotPresent(launcher)
        packageManager.addIntentFilterForActivity(
            launcher, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
        assertEquals(launcher, context.packageManager.getLaunchIntentForPackage(context.packageName)?.component)
        val service = Robolectric.buildService(NotificationOnlyService::class.java).create()
        val factory = OzeroNotificationFactory(context)
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        try {
            assertTrue(factory.enterForeground(service.get()))
            val foreground = shadowOf(service.get())
            assertEquals(OzeroNotificationFactory.NOTIFICATION_ID, foreground.lastForegroundNotificationId)
            val initial = assertNotNull(foreground.lastForegroundNotification)
            assertEquals("Ozero VPN активен", initial.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertNull(initial.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertNull(initial.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            val target = assertNotNull(initial.contentIntent)
            assertEquals(1, manager.allNotifications.size)
            assertEquals(
                target, assertNotNull(manager.getNotification(OzeroNotificationFactory.NOTIFICATION_ID)).contentIntent,
            )
            val pending = shadowOf(target)
            assertEquals(launcher, pending.savedIntent.component)
            assertTrue(pending.flags and PendingIntent.FLAG_IMMUTABLE != 0)
            assertTrue(pending.flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
            assertTrue(initial.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertTrue(initial.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)

            val sample = TunnelStats(1, 1024, 2, 2048, 16_000, 128.0, 256.0, sessionStartMs = 1_000)
            val text = NotificationStatsFormatter.format(sample, "", nowMs = 16_000)
            factory.notifyStats(text)
            val updated = assertNotNull(manager.getNotification(OzeroNotificationFactory.NOTIFICATION_ID))
            assertEquals(1, manager.allNotifications.size)
            assertEquals("↓ 128 B/s  ↑ 256 B/s", updated.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(
                "↓ 128 B/s  ↑ 256 B/s\n↓ 2.0 KB / ↑ 1.0 KB  00:15",
                updated.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
            )
            assertEquals(target, updated.contentIntent)
            assertEquals(launcher, shadowOf(updated.contentIntent).savedIntent.component)
            assertTrue(updated.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertTrue(updated.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            updated.contentIntent.send()
            assertEquals(launcher, shadowOf(context).nextStartedActivity.component)
        } finally {
            service.destroy()
        }
    }

    class NotificationLauncher : Activity()

    class NotificationOnlyService : Service() {
        override fun onBind(intent: Intent?): IBinder? = null
    }

    @Test
    fun `notifyStats ignores null and replaces the same active notification with full details`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        val factory = OzeroNotificationFactory(context)
        factory.notifyStats(null)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())

        factory.notifyStats("Connected\n2 peers")
        factory.notifyStats("Reconnecting\n3 peers")

        val active = shadowOf(manager).allNotifications
        assertEquals(1, active.size)
        assertNotNull(shadowOf(manager).getNotification(OzeroNotificationFactory.NOTIFICATION_ID))
        assertEquals(
            "Reconnecting",
            active.single().extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertEquals(
            "Reconnecting\n3 peers",
            active.single().extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
        )
    }

    @Test
    fun `notifyStats ignores unavailable manager and contains notification manager failures`() {
        val noManagerContext = mockk<Context>()
        every { noManagerContext.getSystemService(NotificationManager::class.java) } returns null
        OzeroNotificationFactory(noManagerContext).notifyStats("Connected")

        val brokenContext = mockk<Context>()
        every { brokenContext.getSystemService(NotificationManager::class.java) } throws
            IllegalStateException("notification service unavailable")
        OzeroNotificationFactory(brokenContext).notifyStats("Connected")
    }

    @Test
    fun `enterForeground uses special use then manifest fallback on Android 14`() {
        val service = foregroundService(throwOnSpecialUse = true)

        val result = OzeroNotificationFactory(RuntimeEnvironment.getApplication()).enterForeground(service.service)

        assertTrue(result)
        assertEquals(
            listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST,
            ),
            service.foregroundTypes,
        )
    }

    @Test
    fun `enterForeground accepts special use on Android 14 when the system permits it`() {
        val service = foregroundService()

        val result = OzeroNotificationFactory(RuntimeEnvironment.getApplication()).enterForeground(service.service)

        assertTrue(result)
        assertEquals(listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE), service.foregroundTypes)
    }

    @Test
    fun `enterForeground reports false after both Android 14 foreground attempts fail`() {
        val service = foregroundService(failAllForegroundCalls = true)

        val result = OzeroNotificationFactory(RuntimeEnvironment.getApplication()).enterForeground(service.service)

        assertFalse(result)
        assertEquals(2, service.foregroundTypes.size)
    }

    @Test
    @Config(sdk = [33])
    fun `enterForeground uses legacy service overload before Android 14`() {
        val service = foregroundService()

        val result = OzeroNotificationFactory(RuntimeEnvironment.getApplication()).enterForeground(service.service)

        assertTrue(result)
        assertEquals(1, service.legacyForegroundCalls[0])
        assertTrue(service.foregroundTypes.isEmpty())
    }

    private data class ForegroundServiceProbe(
        val service: Service,
        val foregroundTypes: MutableList<Int>,
        val legacyForegroundCalls: IntArray,
    )

    private fun foregroundService(
        throwOnSpecialUse: Boolean = false,
        failAllForegroundCalls: Boolean = false,
    ): ForegroundServiceProbe {
        val service = mockk<Service>()
        val foregroundTypes = mutableListOf<Int>()
        val legacyForegroundCalls = intArrayOf(0)
        every { service.startForeground(any(), any(), any()) } answers {
            val type = thirdArg<Int>()
            foregroundTypes += type
            if (failAllForegroundCalls ||
                (throwOnSpecialUse && type == ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            ) {
                throw SecurityException("foreground type rejected")
            }
        }
        every { service.startForeground(any(), any()) } answers {
            legacyForegroundCalls[0] += 1
            if (failAllForegroundCalls) throw SecurityException("legacy foreground rejected")
        }
        return ForegroundServiceProbe(service, foregroundTypes, legacyForegroundCalls)
    }

    private class ContextWithoutNotificationManager(base: Context) : ContextWrapper(base) {
        override fun getSystemService(name: String): Any? =
            if (name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
    }
}
