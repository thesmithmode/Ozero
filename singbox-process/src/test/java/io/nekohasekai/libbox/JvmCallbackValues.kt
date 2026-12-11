package io.nekohasekai.libbox

class ExchangeContext {
    val answers = mutableListOf<String>()
    val errors = mutableListOf<Int>()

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
}

class SystemProxyStatus {
    var available = true
    var enabled = true
}
