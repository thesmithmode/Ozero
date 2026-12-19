package ru.ozero.app.ui.splittunnel

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPackageManager
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DefaultAppListProviderRuntimeCoverageTest {

    @Test
    fun `loadApps cache is reused until broadcast invalidates it`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val shadowPm = packageManager()
        shadowPm.installPackage(packageInfo("pkg.one", "One", system = false))
        val provider = DefaultAppListProvider(context)

        val first = provider.loadApps()
        val cached = provider.loadApps()
        shadowPm.installPackage(packageInfo("pkg.two", "Two", system = false))
        provider.invalidateForTest("pkg.two")
        val refreshed = provider.loadApps()

        assertEquals(listOf("pkg.one"), first.map { it.packageName })
        assertEquals(listOf("pkg.one"), cached.map { it.packageName })
        assertTrue(refreshed.any { it.packageName == "pkg.two" })
    }

    @Test
    fun `loadIcon caches missing result until invalidated and then reloads`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val shadowPm = packageManager()
        val provider = DefaultAppListProvider(context)

        assertNull(provider.loadIcon("pkg.missing"))
        shadowPm.installPackage(packageInfo("pkg.missing", "Missing", system = false))
        shadowPm.setApplicationIcon(
            "pkg.missing",
            BitmapDrawable(context.resources, Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)),
        )
        assertNull(provider.loadIcon("pkg.missing"))
        provider.invalidateForTest("pkg.missing")

        assertNotNull(provider.loadIcon("pkg.missing"))
    }

    @Test
    fun `packageChanges emits and invalidates list cache on broadcast`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val shadowPm = packageManager()
        shadowPm.installPackage(packageInfo("pkg.broadcast", "Broadcast", system = false))
        val provider = DefaultAppListProvider(context)
        val collector = launch { provider.packageChanges.collect { } }

        try {
            advanceUntilIdle()
            provider.loadApps()
            shadowPm.installPackage(packageInfo("pkg.added", "Added", system = false))
            context.sendBroadcast(
                Intent(Intent.ACTION_PACKAGE_REPLACED).apply {
                    data = android.net.Uri.parse("package:pkg.broadcast")
                },
            )
            shadowOf(android.os.Looper.getMainLooper()).idle()
            advanceUntilIdle()

            assertTrue(provider.loadApps().any { it.packageName == "pkg.added" })
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `launcher metadata fills gaps without replacing permission results`() = runTest {
        val pm = mockk<PackageManager>()
        val launcher = mockk<LauncherApps>()
        val context = mockk<Context>()
        val user = android.os.Process.myUserHandle()
        val known = packageInfo("pkg.known", "Known", system = false)
        val duplicate = mockk<LauncherActivityInfo>()
        val extra = mockk<LauncherActivityInfo>()
        val unavailable = object : ApplicationInfo() {
            override fun loadLabel(pm: PackageManager): CharSequence = error("resource unavailable")
        }.apply { packageName = "pkg.extra" }
        every { context.packageName } returns "pkg.self"
        every { context.packageManager } returns pm
        every { context.getSystemService(Context.LAUNCHER_APPS_SERVICE) } returns launcher
        every { pm.getPackagesHoldingPermissions(any(), 0) } returns listOf(known, PackageInfo())
        every { launcher.profiles } returns listOf(user)
        every { launcher.getActivityList(null, user) } returns listOf(duplicate, extra)
        every { duplicate.applicationInfo } returns
            requireNotNull(packageInfo("pkg.known", "Duplicate", system = true).applicationInfo)
        every { extra.applicationInfo } returns unavailable

        val apps = DefaultAppListProvider(context).loadApps()

        assertEquals(listOf("pkg.known", "pkg.extra"), apps.map { it.packageName })
        assertEquals(listOf("Known", "pkg.extra"), apps.map { it.label })
    }

    @Test
    fun `invalidation during load and refresh prevents stale snapshots from entering cache`() = runTest {
        val context = mockk<Context>()
        val pm = mockk<PackageManager>()
        every { context.packageName } returns "pkg.self"
        every { context.packageManager } returns pm
        every { context.getSystemService(Context.LAUNCHER_APPS_SERVICE) } returns null
        val provider = DefaultAppListProvider(context)
        var reads = 0
        every { pm.getPackagesHoldingPermissions(any(), 0) } answers {
            reads++
            when (reads) {
                1 -> provider.invalidateForTest(" ")
                3 -> provider.invalidateForTest("pkg.3")
            }
            listOf(packageInfo("pkg.$reads", "App", system = false))
        }

        assertEquals("pkg.1", provider.loadApps().single().packageName)
        assertEquals("pkg.2", provider.loadApps().single().packageName)
        assertEquals("pkg.3", provider.refreshApps().single().packageName)
        val reload = async(start = CoroutineStart.UNDISPATCHED) { provider.loadApps() }
        val concurrent = async(start = CoroutineStart.UNDISPATCHED) { provider.loadApps() }
        assertEquals("pkg.4", reload.await().single().packageName)
        assertSame(reload.await(), concurrent.await())
        assertEquals(4, reads)
    }

    @Test
    fun `portrait icons preserve aspect ratio across a batch and a broken drawable stays isolated`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val pm = packageManager()
        val provider = DefaultAppListProvider(context)
        val bitmap = Bitmap.createBitmap(64, 192, Bitmap.Config.ARGB_8888)
        val broken = mockk<Drawable>()
        every { broken.intrinsicWidth } throws IllegalStateException("broken drawable")
        pm.installPackage(packageInfo("pkg.broken", "Broken", system = false))
        pm.setApplicationIcon("pkg.broken", broken)

        assertNull(provider.loadIcon("pkg.broken"))
        repeat(32) { index ->
            val name = "pkg.icon$index"
            pm.installPackage(packageInfo(name, "Icon", system = false))
            pm.setApplicationIcon(name, BitmapDrawable(context.resources, bitmap))
            val icon = assertNotNull(provider.loadIcon(name))
            assertEquals(32, icon.width)
            assertEquals(96, icon.height)
        }
        assertEquals(32, provider.loadIcon("pkg.icon0")?.width)
    }

    private fun DefaultAppListProvider.invalidateForTest(packageName: String?) {
        val method = javaClass.getDeclaredMethod("invalidatePackage", String::class.java)
        method.isAccessible = true
        method.invoke(this, packageName)
    }

    private fun packageInfo(
        packageName: String,
        label: String,
        system: Boolean,
    ) = android.content.pm.PackageInfo().apply {
        this.packageName = packageName
        requestedPermissions = arrayOf(android.Manifest.permission.INTERNET)
        applicationInfo = android.content.pm.ApplicationInfo().apply {
            this.packageName = packageName
            name = packageName
            nonLocalizedLabel = label
            flags = if (system) android.content.pm.ApplicationInfo.FLAG_SYSTEM else 0
        }
    }

    private fun packageManager(): ShadowPackageManager =
        Shadow.extract(RuntimeEnvironment.getApplication().packageManager)
}
