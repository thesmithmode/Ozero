package ru.ozero.desktop.vpn.windows.service

/** A failed shared RPC must revoke the whole pipe, not merely release one borrower. */
internal interface WindowsAbortableBrokerPipe : WindowsBrokerPipe {
    fun abort()
}

/** Serializes control RPCs and keeps the authenticated pipe alive while either dependent lease owns it. */
internal class WindowsSharedBrokerPipe(private val pipe: WindowsBrokerPipe) {
    private var references = 0
    private var revoked = false
    private var pipeClosed = false

    @Synchronized
    fun acquire(): WindowsAbortableBrokerPipe {
        check(!revoked && !pipeClosed) { "Windows shared broker connection is unavailable" }
        references++
        return Handle()
    }

    @Synchronized
    private fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response {
        check(!revoked && !pipeClosed) { "Windows shared broker connection is unavailable" }
        return pipe.exchange(request)
    }

    @Synchronized
    private fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
        check(!revoked && !pipeClosed) { "Windows shared broker connection is unavailable" }
        return pipe.stop(request)
    }

    @Synchronized
    private fun abortPipe() {
        revoked = true
        closePipe()
    }

    @Synchronized
    private fun release() {
        check(references > 0) { "Windows shared broker reference was already released" }
        if (references == 1) closePipe()
        references--
    }

    private fun closePipe() {
        if (!pipeClosed) {
            pipe.close()
            pipeClosed = true
        }
    }

    private inner class Handle : WindowsAbortableBrokerPipe {
        private var released = false

        @Synchronized
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response {
            check(!released) { "Windows shared broker reference is closed" }
            return this@WindowsSharedBrokerPipe.exchange(request)
        }

        @Synchronized
        override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
            check(!released) { "Windows shared broker reference is closed" }
            return this@WindowsSharedBrokerPipe.stop(request)
        }

        @Synchronized
        override fun abort() {
            if (!released) abortPipe()
        }

        @Synchronized
        override fun close() {
            if (released) return
            release()
            released = true
        }
    }
}
