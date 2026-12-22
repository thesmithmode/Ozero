package io.nekohasekai.libbox

class ExchangeContext {
    val answers = mutableListOf<String>()
    val errors = mutableListOf<Int>()
    val rawAnswers = mutableListOf<ByteArray>()
    val errno = mutableListOf<Int>()
    var cancellation: Func? = null

    fun onCancel(callback: Func) {
        cancellation = callback
    }

    fun rawSuccess(bytes: ByteArray) {
        rawAnswers.add(bytes)
    }

    fun errnoCode(value: Int) {
        errno.add(value)
    }

    fun success(answer: String) {
        answers.add(answer)
    }

    fun errorCode(code: Int) {
        errors.add(code)
    }
}

class NetworkInterface {
    lateinit var name: String
    lateinit var addresses: StringIterator

    @get:JvmName("getDNSServer")
    @set:JvmName("setDNSServer")
    lateinit var dnsServer: StringIterator

    var index = 0

    @get:JvmName("getMTU")
    @set:JvmName("setMTU")
    var mtu = 0

    var type = -1
    var flags = 0
    var metered = true
}

class ConnectionOwner {
    var userId = 0
    var userName = "unset"
    var packageNames: StringIterator? = null

    fun setAndroidPackageNames(names: StringIterator) {
        packageNames = names
    }
}

class SystemProxyStatus {
    var available = true
    var enabled = true
}
