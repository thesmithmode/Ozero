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
import android.os.TransactionTooLargeException
import android.os.RemoteException
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPackageManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        val context = mockk<Context>()
        val pm = mockk<PackageManager>()
        every { context.packageManager } returns pm
        val resources = RuntimeEnvironment.getApplication().resources
        val drawable = BitmapDrawable(resources, Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))
        var installed = false
        var reads = 0
        every { pm.getApplicationIcon("pkg.missing") } answers {
            reads++
            if (!installed) throw PackageManager.NameNotFoundException("pkg.missing")
            drawable
        }
        val provider = DefaultAppListProvider(context)

        assertNull(provider.loadIcon("pkg.missing"))
        installed = true
        assertNull(provider.loadIcon("pkg.missing"))
        assertEquals(1, reads)
        provider.invalidateForTest("pkg.missing")

        assertNotNull(provider.loadIcon("pkg.missing"))
        assertEquals(2, reads)
    }

    @Test
    fun `temporary package manager icon failure is retried on the next normal load`() = runTest {
        val context = mockk<Context>()
        val pm = mockk<PackageManager>()
        every { context.packageManager } returns pm
        val resources = RuntimeEnvironment.getApplication().resources
        val drawable = BitmapDrawable(resources, Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888))
        val failure = RuntimeException(TransactionTooLargeException("fixture Binder read failed"))
        var reads = 0
        every { pm.getApplicationIcon("pkg.transient") } answers {
            if (++reads == 1) throw failure
            drawable
        }
        val provider = DefaultAppListProvider(context)
        assertNull(provider.loadIcon("pkg.transient"))
        val loaded = assertNotNull(provider.loadIcon("pkg.transient"))
        assertEquals(12, loaded.width)
        assertSame(loaded, provider.loadIcon("pkg.transient"))
        assertEquals(2, reads)
    }

    @Test
    fun `temporary drawable conversion failure is not cached as missing package`() = runTest {
        val context = mockk<Context>()
        val pm = mockk<PackageManager>()
        every { context.packageManager } returns pm
        val unavailable = mockk<BitmapDrawable>()
        every { unavailable.bitmap } returns null
        val resources = RuntimeEnvironment.getApplication().resources
        val drawable = BitmapDrawable(resources, Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888))
        var reads = 0
        every { pm.getApplicationIcon("pkg.transient") } answers {
            if (++reads == 1) unavailable else drawable
        }
        val provider = DefaultAppListProvider(context)
        assertNull(provider.loadIcon("pkg.transient"))
        val loaded = assertNotNull(provider.loadIcon("pkg.transient"))
        assertSame(loaded, provider.loadIcon("pkg.transient"))
        assertEquals(2, reads)
    }

    @Test
    fun `install while a missing icon is in flight does not leave it permanently missing`() = runTest {
        verifyLatestIcon(firstMissing = true)
    }

    @Test
    fun `replacement during icon loading does not publish the old drawable`() = runTest {
        verifyLatestIcon(firstMissing = false)
    }

    private suspend fun TestScope.verifyLatestIcon(firstMissing: Boolean) {
        val resources = RuntimeEnvironment.getApplication().resources
        val context = mockk<Context>()
        val pm = mockk<PackageManager>()
        every { context.packageManager } returns pm
        val provider = DefaultAppListProvider(context)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        val old = BitmapDrawable(resources, Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))
        val current = BitmapDrawable(resources, Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888))
        every { pm.getApplicationIcon("pkg.changed") } answers {
            if (reads.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                if (firstMissing) throw PackageManager.NameNotFoundException("previous version")
                old
            } else {
                current
            }
        }

        val pending = async { provider.loadIcon("pkg.changed") }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) })
            provider.invalidateForTest("pkg.changed")
        } finally {
            release.countDown()
        }
        val loaded = assertNotNull(pending.await())
        assertEquals(12, loaded.width)
        assertSame(loaded, provider.loadIcon("pkg.changed"))
        assertEquals(2, reads.get())
    }

    @Test
    fun `overlapping positive icon survives a late missing lookup even after eviction`() = runTest {
        verifyConcurrentPositiveWins(negativeBeforePositive = false)
    }

    @Test
    fun `concurrent positive does not leave an earlier missing result cached`() = runTest {
        verifyConcurrentPositiveWins(negativeBeforePositive = true)
    }

    private suspend fun TestScope.verifyConcurrentPositiveWins(negativeBeforePositive: Boolean) {
        val resources = RuntimeEnvironment.getApplication().resources
        val context = mockk<Context>()
        val pm = mockk<PackageManager>()
        every { context.packageManager } returns pm
        val provider = DefaultAppListProvider(context, iconCacheMaxEntries = 1)
        val firstEntered = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val reads = AtomicInteger()
        val drawable = BitmapDrawable(resources, Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888))
        every { pm.getApplicationIcon("pkg.other") } returns drawable
        every { pm.getApplicationIcon("pkg.changed") } answers {
            when (reads.incrementAndGet()) {
                1 -> {
                    firstEntered.countDown()
                    check(releaseFirst.await(10, TimeUnit.SECONDS))
                    throw PackageManager.NameNotFoundException("previous result")
                }
                2 -> {
                    secondEntered.countDown()
                    check(releaseSecond.await(10, TimeUnit.SECONDS))
                }
            }
            drawable
        }

        val negative = async { provider.loadIcon("pkg.changed") }
        try {
            assertTrue(withContext(Dispatchers.IO) { firstEntered.await(10, TimeUnit.SECONDS) })
            val positive = async { provider.loadIcon("pkg.changed") }
            assertTrue(withContext(Dispatchers.IO) { secondEntered.await(10, TimeUnit.SECONDS) })

            if (negativeBeforePositive) {
                releaseFirst.countDown()
                assertNull(negative.await())
                releaseSecond.countDown()
                assertNotNull(positive.await())
            } else {
                releaseSecond.countDown()
                val winner = assertNotNull(positive.await())
                assertNotNull(provider.loadIcon("pkg.other"))
                releaseFirst.countDown()
                assertSame(winner, negative.await())
            }
            // A negative marker must not hide the successful package after LRU eviction.
            assertNotNull(provider.loadIcon("pkg.other"))
            assertEquals(12, assertNotNull(provider.loadIcon("pkg.changed")).width)
            assertEquals(3, reads.get())
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
        }
    }

    @Test
    fun `cancelled stale generation cannot release a newer overlapping icon owner`() = runTest {
        val resources = RuntimeEnvironment.getApplication().resources
        val context = mockk<Context>()
        val pm = mockk<PackageManager>()
        every { context.packageManager } returns pm
        val provider = DefaultAppListProvider(context, iconCacheMaxEntries = 1)
        val oldEntered = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val freshEntered = CountDownLatch(1)
        val releaseFresh = CountDownLatch(1)
        val reads = AtomicInteger()
        val oldDrawable = BitmapDrawable(resources, Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))
        val freshDrawable = BitmapDrawable(resources, Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888))
        every { pm.getApplicationIcon("pkg.other") } returns freshDrawable
        every { pm.getApplicationIcon("pkg.changed") } answers {
            when (reads.incrementAndGet()) {
                1 -> {
                    oldEntered.countDown()
                    check(releaseOld.await(10, TimeUnit.SECONDS))
                    oldDrawable
                }
                2 -> {
                    freshEntered.countDown()
                    check(releaseFresh.await(10, TimeUnit.SECONDS))
                    throw PackageManager.NameNotFoundException("late replacement read")
                }
                else -> freshDrawable
            }
        }

        val old = async { provider.loadIcon("pkg.changed") }
        try {
            assertTrue(withContext(Dispatchers.IO) { oldEntered.await(10, TimeUnit.SECONDS) })
            provider.invalidateForTest("pkg.changed")
            val missing = async { provider.loadIcon("pkg.changed") }
            assertTrue(withContext(Dispatchers.IO) { freshEntered.await(10, TimeUnit.SECONDS) })
            old.cancel()
            releaseOld.countDown()
            old.join()

            val winner = assertNotNull(provider.loadIcon("pkg.changed"))
            assertEquals(12, winner.width)
            assertNotNull(provider.loadIcon("pkg.other"))
            releaseFresh.countDown()
            assertSame(winner, missing.await())
            assertNotNull(provider.loadIcon("pkg.other"))
            assertEquals(12, assertNotNull(provider.loadIcon("pkg.changed")).width)
            assertEquals(4, reads.get())
        } finally {
            releaseOld.countDown()
            releaseFresh.countDown()
        }
    }

    @Test
    fun `cancelled icon read releases its overlap ownership`() = runTest {
        val context = mockk<Context>()
        val pm = mockk<PackageManager>()
        every { context.packageManager } returns pm
        val provider = DefaultAppListProvider(context)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        every { pm.getApplicationIcon("pkg.missing") } answers {
            if (reads.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            throw PackageManager.NameNotFoundException("missing")
        }

        val pending = async { provider.loadIcon("pkg.missing") }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) })
            pending.cancel()
        } finally {
            release.countDown()
        }
        pending.join()
        assertNull(provider.loadIcon("pkg.missing"))
        assertNull(provider.loadIcon("pkg.missing"))
        assertEquals(2, reads.get())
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
    fun `cancelled launcher profile read propagates cancellation and does not cache metadata`() =
        verifyProfileRetry(CancellationException("cancelled"))

    @Test
    fun `launcher binder failure is propagated and does not cache incomplete metadata`() =
        verifyProfileRetry(IllegalStateException(RemoteException("fixture")))

    private inline fun <reified T : Throwable> verifyProfileRetry(failure: T) = runTest {
        val pm = mockk<PackageManager>()
        val launcher = mockk<LauncherApps>()
        val context = mockk<Context>()
        val user = android.os.Process.myUserHandle()
        val activity = mockk<LauncherActivityInfo>()
        every { context.packageName } returns "pkg.self"
        every { context.packageManager } returns pm
        every { context.getSystemService(Context.LAUNCHER_APPS_SERVICE) } returns launcher
        every { pm.getPackagesHoldingPermissions(any(), 0) } returns emptyList()
        every { launcher.profiles } returns listOf(user)
        var reads = 0
        every { launcher.getActivityList(null, user) } answers {
            if (++reads == 1) throw failure
            listOf(activity)
        }
        every { activity.applicationInfo } returns
            requireNotNull(packageInfo("pkg.profile", "Profile", system = false).applicationInfo)
        val provider = DefaultAppListProvider(context)

        assertFailsWith<T> { provider.loadApps() }
        assertEquals(listOf("pkg.profile"), provider.loadApps().map { it.packageName })
        assertEquals(2, reads)
    }

    @Test
    fun `oversized launcher profile returns uncached partial results and continues other profiles`() = runTest {
        val pm = mockk<PackageManager>()
        val launcher = mockk<LauncherApps>()
        val context = mockk<Context>()
        val oversized = mockk<android.os.UserHandle>()
        val available = android.os.Process.myUserHandle()
        val activity = mockk<LauncherActivityInfo>()
        every { context.packageName } returns "pkg.self"
        every { context.packageManager } returns pm
        every { context.getSystemService(Context.LAUNCHER_APPS_SERVICE) } returns launcher
        every { pm.getPackagesHoldingPermissions(any(), 0) } returns
            listOf(packageInfo("pkg.base", "Base", system = false))
        every { launcher.profiles } returns listOf(oversized, available)
        var reads = 0
        every { launcher.getActivityList(null, oversized) } answers {
            reads++
            throw IllegalStateException(TransactionTooLargeException("fixture"))
        }
        every { launcher.getActivityList(null, available) } returns listOf(activity)
        every { activity.applicationInfo } returns
            requireNotNull(packageInfo("pkg.profile", "Profile", system = false).applicationInfo)
        val provider = DefaultAppListProvider(context)

        assertEquals(listOf("pkg.base", "pkg.profile"), provider.loadApps().map { it.packageName })
        assertEquals(listOf("pkg.base", "pkg.profile"), provider.loadApps().map { it.packageName })
        assertEquals(listOf("pkg.base", "pkg.profile"), provider.refreshApps().map { it.packageName })
        assertEquals(3, reads)
    }

    @Test
    fun `oversized base query propagates and next load can recover`() = runTest {
        val pm = mockk<PackageManager>()
        val context = mockk<Context>()
        every { context.packageName } returns "pkg.self"
        every { context.packageManager } returns pm
        every { context.getSystemService(Context.LAUNCHER_APPS_SERVICE) } returns null
        var reads = 0
        every { pm.getPackagesHoldingPermissions(any(), 0) } answers {
            if (++reads == 1) throw IllegalStateException(TransactionTooLargeException("fixture"))
            listOf(packageInfo("pkg.base", "Base", system = false))
        }
        val provider = DefaultAppListProvider(context)

        assertFailsWith<RuntimeException> { provider.loadApps() }
        assertEquals(listOf("pkg.base"), provider.loadApps().map { it.packageName })
        assertEquals(2, reads)
    }

    @Test
    fun `unavailable launcher profile does not prevent reading another profile`() = runTest {
        val pm = mockk<PackageManager>()
        val launcher = mockk<LauncherApps>()
        val context = mockk<Context>()
        val unavailable = mockk<android.os.UserHandle>()
        val available = android.os.Process.myUserHandle()
        val activity = mockk<LauncherActivityInfo>()
        every { context.packageName } returns "pkg.self"
        every { context.packageManager } returns pm
        every { context.getSystemService(Context.LAUNCHER_APPS_SERVICE) } returns launcher
        every { pm.getPackagesHoldingPermissions(any(), 0) } returns emptyList()
        every { launcher.profiles } returns listOf(unavailable, available)
        every { launcher.getActivityList(null, unavailable) } throws SecurityException("locked")
        every { launcher.getActivityList(null, available) } returns listOf(activity)
        every { activity.applicationInfo } returns
            requireNotNull(packageInfo("pkg.profile", "Profile", system = false).applicationInfo)

        val apps = DefaultAppListProvider(context).loadApps()

        assertEquals(listOf("pkg.profile"), apps.map { it.packageName })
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
        val fourthEntered = CountDownLatch(1)
        val releaseFourth = CountDownLatch(1)
        every { pm.getPackagesHoldingPermissions(any(), 0) } answers {
            reads++
            when (reads) {
                1 -> provider.invalidateForTest(" ")
                3 -> provider.invalidateForTest("pkg.3")
                4 -> {
                    fourthEntered.countDown()
                    check(releaseFourth.await(10, TimeUnit.SECONDS))
                }
            }
            listOf(packageInfo("pkg.$reads", "App", system = false))
        }

        assertEquals("pkg.1", provider.loadApps().single().packageName)
        assertEquals("pkg.2", provider.loadApps().single().packageName)
        assertEquals("pkg.3", provider.refreshApps().single().packageName)
        val reload = async(start = CoroutineStart.UNDISPATCHED) { provider.loadApps() }
        try {
            assertTrue(withContext(Dispatchers.IO) { fourthEntered.await(10, TimeUnit.SECONDS) })
            val concurrent = async(start = CoroutineStart.UNDISPATCHED) { provider.loadApps() }
            releaseFourth.countDown()
            assertEquals("pkg.4", reload.await().single().packageName)
            assertSame(reload.await(), concurrent.await())
            assertEquals(4, reads)
        } finally {
            releaseFourth.countDown()
        }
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
