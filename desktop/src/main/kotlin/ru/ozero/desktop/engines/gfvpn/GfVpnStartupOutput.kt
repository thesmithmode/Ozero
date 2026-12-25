package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal enum class GfVpnExitCause(val explanation: String) {
    LOCAL_BIND("локальный порт уже занят"),
    PERMISSION("нет разрешения"),
    CERTIFICATE("сертификат не принят"),
    VLESS_SECURITY("VLESS без TLS требует частный IP или домен"),
}

internal class GfVpnRuntimeExit(code: Int, val kind: GfVpnExitCause?) : IllegalStateException() {
    val safeDescription = "Runtime завершился при запуске: код $code" +
        (kind?.let { " (${it.explanation})" } ?: "")
}

/** Drain the full pipe, but only classify a bounded startup prefix. No child text is ever exposed or logged. */
internal class GfVpnStartupOutput(port: Int, stream: () -> InputStream) {
    private val done = CountDownLatch(1)

    @Volatile private var cause: GfVpnExitCause? = null

    init {
        Thread({
            try {
                stream().use { input ->
                    val buffer = ByteArray(2048)
                    var budget = 128 * 1024
                    val detector = GfVpnExitDetector(port)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        val size = minOf(budget, count)
                        if (size > 0 && cause != GfVpnExitCause.LOCAL_BIND) {
                            for (offset in 0 until size) detector.accept(buffer[offset])
                            cause = detector.cause
                            budget -= size
                        }
                        buffer.fill(0, 0, count)
                    }
                }
            } catch (_: IOException) {
                // A child can close its own pipe before exit; its numeric status remains authoritative.
            } finally {
                done.countDown()
            }
        }, "ozero-gfvpn-output").apply {
            isDaemon = true
            start()
        }
    }

    fun failure(code: Int): GfVpnRuntimeExit {
        // A grandchild may retain stdout. Do not let it hold up cleanup or fallback.
        done.await(200, TimeUnit.MILLISECONDS)
        return GfVpnRuntimeExit(code, cause)
    }
}

/** Match known ASCII signatures across read boundaries without retaining a single byte of log text. */
private class GfVpnExitDetector(port: Int) {
    var cause: GfVpnExitCause? = null
        private set
    private val tokens = listOf(
        "127.0.0.1:$port: bind: address already in use" to GfVpnExitCause.LOCAL_BIND,
        "127.0.0.1:$port: address already in use" to GfVpnExitCause.LOCAL_BIND,
        "127.0.0.1:$port: bind: only one usage of each socket address" to GfVpnExitCause.LOCAL_BIND,
        "127.0.0.1:$port: bind: address is already in use" to GfVpnExitCause.LOCAL_BIND,
        "permission denied" to GfVpnExitCause.PERMISSION,
        "x509:" to GfVpnExitCause.CERTIFICATE,
        "vless without tls or other encryption is prohibited" to GfVpnExitCause.VLESS_SECURITY,
    ).map { (text, kind) -> Token(text, kind, kind == GfVpnExitCause.LOCAL_BIND) }

    fun accept(byte: Byte) {
        if (cause == GfVpnExitCause.LOCAL_BIND) return
        val value = (byte.toInt() and 255).toChar().lowercaseChar()
        for (token in tokens) {
            if (token.accept(value)) cause = token.kind
        }
    }

    private class Token(
        private val text: String,
        val kind: GfVpnExitCause,
        private val requireAddressBoundary: Boolean,
    ) {
        // Only prefix lengths persist between chunks, never a substring of the runtime output.
        private val prefix = IntArray(text.length).also { table ->
            var matched = 0
            for (i in 1 until text.length) {
                while (matched > 0 && text[i] != text[matched]) matched = table[matched - 1]
                if (text[i] == text[matched]) matched++
                table[i] = matched
            }
        }
        private var pos = 0

        private var previous: Char? = null

        fun accept(char: Char): Boolean {
            while (pos > 0 && char != text[pos]) pos = prefix[pos - 1]
            val atAddressBoundary = !requireAddressBoundary ||
                previous == null ||
                previous?.let { !it.isLetterOrDigit() && it != '.' && it != ':' } == true
            if (char == text[pos] && (pos > 0 || atAddressBoundary)) pos++
            previous = char
            if (pos != text.length) return false
            pos = prefix[pos - 1]
            return true
        }
    }
}
