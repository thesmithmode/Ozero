package ru.ozero.singboxprocess

import android.content.Context
import android.net.ConnectivityManager
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.lang.reflect.Constructor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxRuntimeCallbacksMatrixTest {

    @Test
    fun `command server handler keeps system proxy disabled and records native messages`() {
        val emitted = mutableListOf<String>()
        val diagnostics = NativeFailureDiagnostics(emitted::add)
        val handler = newHandler(ownerId = 700L, diagnostics = diagnostics)

        handler.call("serviceStop")
        handler.call("serviceReload")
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
        assertFalse((platform.call("getInterfaces") as io.nekohasekai.libbox.NetworkInterfaceIterator).hasNext())

        val tunOptions = Class.forName("io.nekohasekai.libbox.TunOptions").getDeclaredConstructor().newInstance()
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
        val tunOptions = Class.forName("io.nekohasekai.libbox.TunOptions").getDeclaredConstructor().newInstance()

        assertEquals(91, platform.call("openTun", tunOptions))
    }

    private fun newHandler(ownerId: Long, diagnostics: NativeFailureDiagnostics): Any {
        val type = Class.forName("ru.ozero.singboxprocess.SingboxRuntime\$OzeroCommandServerHandler")
        val role = SingboxRuntimeRole.VPN_PROXY
        val constructor = type.declaredConstructors.single { it.parameterCount == 3 }
        constructor.isAccessible = true
        return constructor.newInstance(ownerId, role, diagnostics)
    }

    private fun newPlatform(context: Context, tunFd: Int, detached: DetachedTunFd?): Any {
        val type = Class.forName("ru.ozero.singboxprocess.SingboxRuntime\$OzeroPlatformInterface")
        val constructor: Constructor<*> = type.declaredConstructors.single { it.parameterCount == 5 }
        constructor.isAccessible = true
        return constructor.newInstance(
            context,
            tunFd,
            SingboxProtectorBridge(mockk(relaxed = true)),
            detached,
            NativeFailureDiagnostics {},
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
