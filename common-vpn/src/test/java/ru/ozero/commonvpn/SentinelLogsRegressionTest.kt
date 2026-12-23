package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class SentinelLogsRegressionTest {

    private val gatewaySrc by lazy { read("src/main/java/ru/ozero/commonvpn/HevTunnelGateway.kt") }
    private val shutdownSrc by lazy { read("src/main/java/ru/ozero/commonvpn/ShutdownCoordinator.kt") }

    @Test
    fun `gateway start логирует libraryLoaded ДО проверки isLoaded`() {
        val body = funBody(gatewaySrc, "start")
        val libraryLoadedIdx = body.indexOf("libraryLoaded=")
        val checkIdx = body.indexOf("if (!loader.libraryLoaded)")
        assertTrue(
            libraryLoadedIdx in 0 until checkIdx,
            "gateway.start должен логировать libraryLoaded ДО проверки isLoaded — иначе lazy " +
                "loadLibrary может крашнуть на этапе проверки и мы не узнаем причину.",
        )
    }

    @Test
    fun `gateway передаёт копию TUN в nativeStart`() {
        val body = funBody(gatewaySrc, "start")
        assertTrue(
            body.contains("config.tunPfd.dup()") && body.contains("ownedTun.fd"),
            "Копия защищает native от закрытия исходного FD сервисом.",
        )
        val nativePattern = Regex("nativeStart\\([^,]+,\\s*nativeFd\\)")
        assertTrue(
            nativePattern.containsMatchIn(body),
            "В nativeStart передаётся FD копии.",
        )
    }

    @Test
    fun `gateway закрывает копию после nativeStop`() {
        val stopBody = funBody(gatewaySrc, "stop")
        val nativeStopBody = funBody(gatewaySrc, "stopActive")
        assertTrue(
            nativeStopBody.indexOf("closeTun(") > nativeStopBody.indexOf("nativeStop()"),
            "Копия закрывается после успешного nativeStop.",
        )
        assertTrue(stopBody.contains("stopActive()") && nativeStopBody.contains("nativeStop()"))
    }

    @Test
    fun `service performShutdown закрывает tunFd ПОСЛЕ tunnelGateway_stop`() {
        val body = shutdownSrc.substringAfter("suspend fun performShutdown(")
            .substringBefore("private fun recordSessionEnd")
        val nativeIdx = body.indexOf("tunnelGateway.stop()")
        val closeIdx = body.indexOf("closeOwnedTun(interruptedStartup, nativeStopped)")
        assertTrue(body.contains("val ownedFd = state.tunFdRef.getAndSet(null) ?: return"))
        assertTrue(body.contains("nativeStopped.invokeOnCompletion") && body.contains("ownedFd.close()"))
        assertTrue(nativeIdx >= 0, "tunnelGateway.stop() должен присутствовать в performShutdown")
        assertTrue(closeIdx > nativeIdx, "tunFd close обязан быть ПОСЛЕ tunnelGateway.stop()")
    }

    private fun read(rel: String): String {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, rel)
        check(f.exists()) { "missing: ${f.absolutePath}" }
        return f.readText()
    }

    private fun funBody(src: String, name: String): String {
        val patterns = listOf("override fun $name(", "override suspend fun $name(", "fun $name(", "suspend fun $name(")
        var idx = -1
        for (p in patterns) {
            idx = src.indexOf(p)
            if (idx >= 0) break
        }
        check(idx >= 0) { "fun $name not found" }
        val openIdx = src.indexOf('{', idx)
        check(openIdx >= 0)
        var depth = 0
        var i = openIdx
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(openIdx, i + 1)
                }
            }
            i++
        }
        error("unclosed body for $name")
    }
}
