package ru.ozero.desktop.vpn.linux

import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

internal object LinuxAuthPromptBridge {
    @Volatile
    var prompt: ((LinuxAuthPrompt?) -> Unit)? = null
    private var active: LinuxAuthPrompt? = null

    private val pending = ArrayDeque<() -> Unit>()
    private var delivering = false

    fun show(request: LinuxAuthPrompt) {
        val shouldDeliver = synchronized(this) {
            if (active === request) return
            val previous = active
            active = request
            val handler = prompt
            enqueue {
                runCatching { previous?.cancel() }
                if (handler == null) {
                    request.cancel()
                } else {
                    try {
                        handler(request)
                    } catch (_: Throwable) {
                        request.cancel()
                    }
                }
            }
        }
        if (shouldDeliver) deliverPending()
    }

    fun dismiss(request: LinuxAuthPrompt?) {
        val shouldDeliver = synchronized(this) {
            if (request == null || active !== request) return
            request.dismiss()
            active = null
            val handler = prompt
            enqueue { handler?.invoke(null) }
        }
        if (shouldDeliver) deliverPending()
    }

    // Called under the monitor; callbacks are drained in order without holding it.
    private fun enqueue(action: () -> Unit): Boolean {
        pending.addLast(action)
        if (delivering) return false
        delivering = true
        return true
    }

    private fun deliverPending() {
        while (true) {
            val action = synchronized(this) {
                if (pending.isEmpty()) {
                    delivering = false
                    null
                } else {
                    pending.removeFirst()
                }
            } ?: break
            // Delivery may be drained by a different caller; failures must not escape to it.
            runCatching { action() }
        }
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
            if (value.isEmpty() || !completed.compareAndSet(false, true)) return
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
