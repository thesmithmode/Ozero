package ru.ozero.desktop.vpn.linux

import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

internal object LinuxAuthPromptBridge {
    @Volatile
    var prompt: ((LinuxAuthPrompt?) -> Unit)? = null
    private var active: LinuxAuthPrompt? = null

    @Synchronized
    fun show(request: LinuxAuthPrompt) {
        active?.dismiss()
        active = request
        val handler = prompt
        if (handler == null) request.cancel() else handler(request)
    }

    @Synchronized
    fun dismiss(request: LinuxAuthPrompt?) {
        if (request == null || active !== request) return
        request.dismiss()
        active = null
        prompt?.invoke(null)
    }
}

internal class LinuxAuthPrompt internal constructor(
    val prompt: String,
    val echo: Boolean,
    val identityCaption: String?,
    val retryNotice: String? = null,
    val confirmLabel: String = "Authorize and remember",
    private val answer: (ByteArray?) -> Unit,
) {
    private val completed = AtomicBoolean(false)
    fun submit(value: CharArray) {
        try {
            if (!completed.compareAndSet(false, true)) return
            val encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(value))
            val bytes = ByteArray(encoded.remaining())
            encoded.get(bytes)
            if (encoded.hasArray()) encoded.array().fill(0)
            try {
                answer(bytes)
            } finally {
                bytes.fill(0)
            }
        } finally {
            value.fill('\u0000')
        }
    }
    fun cancel() {
        if (completed.compareAndSet(false, true)) answer(null)
    }

    internal fun dismiss() {
        completed.set(true)
    }
}
