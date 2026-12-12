package io.nekohasekai.libbox

class OverrideOptions

class CommandServer(
    val handler: CommandServerHandler,
    val platform: PlatformInterface,
) {
    companion object {
        val calls = mutableListOf<String>()
        var onCloseService: (() -> Unit)? = null
        var onLoad: ((PlatformInterface) -> Unit)? = null
        val failures = mutableMapOf<String, Exception>()

        private fun record(operation: String) {
            calls.add(operation)
            failures.remove(operation)?.let { throw it }
        }
    }

    init {
        record("create")
    }

    fun start() = record("start")

    fun checkConfig(config: String) = record("check:$config")

    fun startOrReloadService(config: String, options: OverrideOptions?) {
        checkNotNull(options)
        record("load:$config")
        onLoad?.invoke(platform)
    }

    fun closeService() {
        record("closeService")
        onCloseService?.invoke()
    }

    fun close() = record("close")
}
