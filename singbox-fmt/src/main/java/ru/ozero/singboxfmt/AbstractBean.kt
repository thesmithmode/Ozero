package ru.ozero.singboxfmt

abstract class AbstractBean {
    var serverAddress: String = "127.0.0.1"
    var serverPort: Int = 1080
    var name: String = ""

    open fun initializeDefaultValues() {}

    fun displayAddress(): String = "$serverAddress:$serverPort"
    fun displayName(): String = if (name.isNotEmpty()) name else displayAddress()
}

abstract class ManualProfileBean : AbstractBean()

fun AbstractBean.hasRequiredOutboundCredentials(): Boolean = when (this) {
    is VLESSBean -> uuid.isNotBlank()
    is VMessBean -> uuid.isNotBlank()
    is TrojanBean -> password.isNotBlank()
    is ShadowsocksBean -> method.isNotBlank() && password.isNotBlank()
    is EnterpriseVpnBean -> username.isNotBlank() && password.isNotBlank()
    is TuicBean -> uuid.isNotBlank() && password.isNotBlank()
    is ModernTlsBean -> password.isNotBlank()
    else -> true
}
