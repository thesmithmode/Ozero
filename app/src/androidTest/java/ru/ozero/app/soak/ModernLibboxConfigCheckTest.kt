package ru.ozero.app.soak

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxcore.Libsingboxgojni
import ru.ozero.singboxsubscription.parser.RawShareLinksParser

/** Runs in the emulator against the AAR packaged in the debug APK, without starting a tunnel. */
@RunWith(AndroidJUnit4::class)
class ModernLibboxConfigCheckTest {
    @Test
    fun bundledCommandClientExposesConnectionEvents() {
        Libsingboxgojni.loadOnce()
        check(Libsingboxgojni.libraryLoaded)
        val handlerType = Class.forName("io.nekohasekai.libbox.CommandClientHandler")
        val optionsType = Class.forName("io.nekohasekai.libbox.CommandClientOptions")
        val options = optionsType.getConstructor().newInstance()
        optionsType.getMethod("addCommand", Int::class.javaPrimitiveType).invoke(options, 4)
        val handler = Proxy.newProxyInstance(handlerType.classLoader, arrayOf(handlerType)) { _, _, _ -> null }
        val client = Class.forName("io.nekohasekai.libbox.Libbox")
            .getMethod("newCommandClient", handlerType, optionsType).invoke(null, handler, options)
        client.javaClass.getMethod("connect")
        client.javaClass.getMethod("disconnect")
        val eventsType = Class.forName("io.nekohasekai.libbox.ConnectionEvents")
        handlerType.getMethod("writeConnectionEvents", eventsType)
        eventsType.getMethod("iterator")
        val iteratorType = Class.forName("io.nekohasekai.libbox.ConnectionEventIterator")
        iteratorType.getMethod("hasNext")
        val eventType = iteratorType.getMethod("next").returnType
        eventType.getMethod("getType")
        val connectionType = eventType.getMethod("getConnection").returnType
        connectionType.getMethod("getNetwork")
        connectionType.getMethod("getOutboundType")
    }

    @Test
    fun bundledLibboxChecksModernProfiles() {
        Libsingboxgojni.loadOnce()
        check(Libsingboxgojni.libraryLoaded)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = File(context.cacheDir, "modern-config-check").apply { mkdirs() }
        val tmp = File(base, "tmp").apply { mkdirs() }
        val optionsClass = Class.forName("io.nekohasekai.libbox.SetupOptions")
        val options = optionsClass.getConstructor().newInstance()
        optionsClass.getMethod("setBasePath", String::class.java).invoke(options, base.absolutePath)
        optionsClass.getMethod("setWorkingPath", String::class.java).invoke(options, base.absolutePath)
        optionsClass.getMethod("setTempPath", String::class.java).invoke(options, tmp.absolutePath)
        Class.forName("io.nekohasekai.libbox.Libbox").getMethod("setup", optionsClass).invoke(null, options)

        val handlerType = Class.forName("io.nekohasekai.libbox.CommandServerHandler")
        val platformType = Class.forName("io.nekohasekai.libbox.PlatformInterface")
        fun stub(type: Class<*>): Any = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        }
        val serverType = Class.forName("io.nekohasekai.libbox.CommandServer")
        val server = serverType.getConstructor(handlerType, platformType)
            .newInstance(stub(handlerType), stub(platformType))
        try {
            val check = serverType.getMethod("checkConfig", String::class.java)
            val links = listOf(
                "hy2://secret@hy.example:443?sni=cert.example&obfs=salamander&obfs-password=mask",
                "tuic://12345678-1234-1234-1234-123456789abc:secret@tuic.example:443?congestion_control=bbr",
                "anytls://secret@any.example:443?sni=cert.example",
            )
            links.forEach { link ->
                val bean = RawShareLinksParser.parse(link).single()
                val config = JSONObject(ConfigBuilder.buildSingboxConfig(bean))
                config.put("experimental", JSONObject().put("clash_api", JSONObject()))
                check.invoke(server, config.toString())
            }
        } finally {
            serverType.getMethod("close").invoke(server)
        }
    }
}
