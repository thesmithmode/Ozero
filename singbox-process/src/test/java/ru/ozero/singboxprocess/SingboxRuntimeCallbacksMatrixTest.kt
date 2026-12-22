package ru.ozero.singboxprocess

import android.content.Context
import android.net.ConnectivityManager
import android.util.Base64
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.UNKNOWN_ANDROID_PACKAGE
import java.lang.reflect.Constructor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxRuntimeCallbacksMatrixTest {

    @Test
    fun `failed certificate conversion drops the entire incomplete trust snapshot`() {
        val loader = SingboxRuntime::class.java.getDeclaredMethod("loadSystemCertificatePem")
        loader.isAccessible = true
        mockkStatic(Base64::class) {
            every { Base64.encodeToString(any<ByteArray>(), Base64.NO_WRAP) } throws
                IllegalArgumentException("encoding failed")
            val anchors = loader.invoke(SingboxRuntime) as List<*>
            assertTrue(anchors.isEmpty())
            io.mockk.verify(exactly = 1) { Base64.encodeToString(any<ByteArray>(), Base64.NO_WRAP) }
        }
    }

    @Test
    fun `every unprotected descriptor fails but only the first failure reaches diagnostics`() {
        val context = mockk<Context>()
        val connectivity = mockk<ConnectivityManager>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns connectivity
        val protector = mockk<SingboxProtectorBridge>()
        every { protector.protect(any()) } returnsMany listOf(false, false, true)
        val emitted = mutableListOf<String>()
        val platform = newPlatform(context, 71, null, protector, NativeFailureDiagnostics(emitted::add))
        for (fd in listOf(72, 73)) {
            val error = assertFailsWith<java.lang.reflect.InvocationTargetException> {
                platform.call("autoDetectInterfaceControl", fd)
            }
            assertEquals("active VPN protect failed", error.cause?.message)
        }
        platform.call("autoDetectInterfaceControl", 74)
        assertTrue(emitted.single().contains("outbound=platform category=PROTECT_FAILED"))
    }

    @Test
    fun `command server handler keeps system proxy disabled and records native messages`() {
        val emitted = mutableListOf<String>()
        val diagnostics = NativeFailureDiagnostics(emitted::add)
        val handler = newHandler(ownerId = 700L, diagnostics = diagnostics)

        handler.call("serviceStop")
        handler.call("serviceReload")
        handler.call("writeDebugMessage", "statistics refreshed")
        assertTrue(emitted.isEmpty())
        handler.call("setSystemProxyEnabled", true)
        val status = handler.call("getSystemProxyStatus")!!

        assertFalse(status.readBoolean("available", "isAvailable", "getAvailable"))
        assertFalse(status.readBoolean("enabled", "isEnabled", "getEnabled"))

        handler.call("writeDebugMessage", "connect failed outbound=primary server=secret.example")

        assertEquals(1, emitted.size)
        assertTrue(emitted.single().contains("category=CONNECT"))
        assertFalse(emitted.single().contains("secret.example"))
    }

    @Test
    fun `platform callbacks expose safe defaults and host-owned tun descriptor lifecycle`() {
        val connectivity = mockk<ConnectivityManager>()
        every { connectivity.allNetworks } returns emptyArray()
        val context = mockk<Context>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns connectivity
        val closes = mutableListOf<Int>()
        val detached = DetachedTunFd(73, closes::add)
        val platform = newPlatform(context, 73, detached)

        assertTrue(platform.call("usePlatformAutoDetectInterfaceControl") as Boolean)
        assertFalse(platform.call("useProcFS") as Boolean)
        assertFalse(platform.call("underNetworkExtension") as Boolean)
        assertFalse(platform.call("includeAllNetworks") as Boolean)
        assertNull(platform.call("readWIFIState"))

        val owner = platform.call("findConnectionOwner", 6, "192.0.2.1", 1234, "198.51.100.2", 443)!!
        assertEquals(-1, owner.readProperty("userId", "getUserId"))
        assertEquals("", owner.readProperty("userName", "getUserName"))
        val names = (owner as io.nekohasekai.libbox.ConnectionOwner).packageNames!!
        assertTrue(names.hasNext())
        assertEquals(UNKNOWN_ANDROID_PACKAGE, names.next())
        assertFalse(names.hasNext())
        assertFalse((platform.call("getInterfaces") as io.nekohasekai.libbox.NetworkInterfaceIterator).hasNext())

        val tunOptions = mockk<io.nekohasekai.libbox.TunOptions>(relaxed = true)
        assertEquals(73, platform.call("openTun", tunOptions))
        assertEquals(TunFdOwnershipState.PROVIDED_TO_LIBBOX, detached.state)
        platform.call("closeTunFd")
        platform.call("closeTunFd")
        assertEquals(listOf(73), closes)
    }

    @Test
    fun `platform keeps legacy tun fd when no detached ownership wrapper is supplied`() {
        val connectivity = mockk<ConnectivityManager>()
        every { connectivity.allNetworks } returns emptyArray()
        val context = mockk<Context>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns connectivity
        val platform = newPlatform(context, 91, detached = null)
        val tunOptions = mockk<io.nekohasekai.libbox.TunOptions>(relaxed = true)

        assertEquals(91, platform.call("openTun", tunOptions))
    }

    @Test
    fun `certificate iterator returns a fresh cursor over PEM trust anchors`() {
        val connectivity = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns connectivity
        val platform = newPlatform(context, 91, detached = null)
        mockkStatic(Base64::class) {
            every { Base64.encodeToString(any<ByteArray>(), Base64.NO_WRAP) } answers {
                java.util.Base64.getEncoder().encodeToString(firstArg<ByteArray>())
            }
            val first = platform.call("systemCertificates") as io.nekohasekai.libbox.StringIterator
            val second = platform.call("systemCertificates") as io.nekohasekai.libbox.StringIterator
            assertTrue(first.hasNext())
            assertEquals(first.len(), second.len())
            val anchors = buildList { while (first.hasNext()) add(first.next()) }
            assertEquals(first.len(), anchors.size)
            assertTrue(anchors.all { it.startsWith("-----BEGIN CERTIFICATE-----") })
            assertEquals(anchors.first(), second.next())
        }
    }

    private fun newHandler(ownerId: Long, diagnostics: NativeFailureDiagnostics): Any {
        val type = Class.forName("ru.ozero.singboxprocess.SingboxRuntime\$OzeroCommandServerHandler")
        val role = SingboxRuntimeRole.VPN_PROXY
        val constructor = type.declaredConstructors.single { it.parameterCount == 3 }
        constructor.isAccessible = true
        return constructor.newInstance(ownerId, role, diagnostics)
    }

    private fun newPlatform(
        context: Context,
        tunFd: Int,
        detached: DetachedTunFd?,
        protector: SingboxProtectorBridge = SingboxProtectorBridge(mockk(relaxed = true)),
        diagnostics: NativeFailureDiagnostics = NativeFailureDiagnostics {},
    ): Any {
        val type = Class.forName("ru.ozero.singboxprocess.SingboxRuntime\$OzeroPlatformInterface")
        val constructor: Constructor<*> = type.declaredConstructors.single { it.parameterCount == 5 }
        constructor.isAccessible = true
        return constructor.newInstance(
            context,
            tunFd,
            protector,
            detached,
            diagnostics,
        )
    }

    private fun Any.call(name: String, vararg args: Any): Any? {
        val method = javaClass.methods.single { it.name == name && it.parameterCount == args.size }
        method.isAccessible = true
        return method.invoke(this, *args)
    }

    private fun Any.readBoolean(fieldName: String, vararg getterNames: String): Boolean =
        readProperty(fieldName, *getterNames) as Boolean

    private fun Any.readProperty(fieldName: String, vararg getterNames: String): Any? {
        getterNames.forEach { getterName ->
            runCatching { javaClass.getMethod(getterName).apply { isAccessible = true }.invoke(this) }
                .getOrNull()
                ?.let { return it }
        }
        return javaClass.getField(fieldName).get(this)
    }
}
