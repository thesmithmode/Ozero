package ru.ozero.singboxprocess.fake

import java.util.concurrent.CountDownLatch

interface CommandClientHandler {
    fun writeConnectionEvents(events: FakeEvents)
}

class CommandClientOptions {
    var command = 0
    fun addCommand(command: Int) {
        this.command = command
    }
}

interface ConnectionEventIterator {
    fun hasNext(): Boolean
    fun next(): FakeEvent?
}

class FakeEvents(private val events: List<FakeEvent?>) {
    fun iterator(): ConnectionEventIterator = object : ConnectionEventIterator {
        private val iterator = events.iterator()
        override fun hasNext() = iterator.hasNext()
        override fun next() = iterator.next()
    }
}

class FakeEvent(val type: Int, val connection: FakeConnection?)
class FakeConnection(val network: String?, val outboundType: String?)

class FakeClient(val handler: CommandClientHandler) {
    @Volatile var disconnected = false
    fun connect() {
        Libbox.connected.countDown()
    }
    fun disconnect() {
        disconnected = true
    }
}

object Libbox {
    @Volatile var lastCommand = 0

    @Volatile var connected = CountDownLatch(1)

    @Volatile lateinit var client: FakeClient

    @JvmStatic
    fun newCommandClient(handler: CommandClientHandler, options: CommandClientOptions): FakeClient {
        lastCommand = options.command
        client = FakeClient(handler)
        return client
    }
}
