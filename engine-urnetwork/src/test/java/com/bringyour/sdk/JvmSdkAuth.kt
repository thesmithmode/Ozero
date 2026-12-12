package com.bringyour.sdk

open class AuthApi {
    var failSetJwt = false
    var byJwt: String = ""
        set(value) {
            check(!failSetJwt) { "session unavailable" }
            field = value
        }
    var create: (NetworkCreateArgs, NetworkCreateCallback) -> Unit = { _, _ -> error("unexpected create") }
    var login: (AuthLoginArgs, AuthLoginCallback) -> Unit = { _, _ -> error("unexpected login") }
    var client: (AuthNetworkClientArgs, AuthNetworkClientCallback) -> Unit = { _, _ -> error("unexpected client") }

    fun networkCreate(args: NetworkCreateArgs, callback: NetworkCreateCallback) = create(args, callback)
    fun authLogin(args: AuthLoginArgs, callback: AuthLoginCallback) = login(args, callback)
    fun authNetworkClient(args: AuthNetworkClientArgs, callback: AuthNetworkClientCallback) = client(args, callback)
}

class WalletAuthArgs {
    var publicKey = ""
    var message = ""
    var signature = ""
    var blockchain = ""
}

class NetworkCreateArgs {
    var userName = ""
    var networkName = ""
    var terms = false
    var guestMode = false
    var walletAuth: WalletAuthArgs? = null
}

class AuthLoginArgs {
    var walletAuth: WalletAuthArgs? = null
}

class AuthNetworkClientArgs {
    var description = ""
    var deviceSpec = ""
}

class AuthLoginResultError(val message: String?)
class AuthLoginResultNetwork(val byJwt: String?)
class AuthLoginResult(
    val network: AuthLoginResultNetwork? = null,
    val error: AuthLoginResultError? = null,
    val walletAuth: WalletAuthArgs? = null,
)

class NetworkCreateResultError(val message: String?)
class NetworkCreateResultNetwork(val byJwt: String?)
class NetworkCreateResult(
    val network: NetworkCreateResultNetwork? = null,
    val error: NetworkCreateResultError? = null,
)

class AuthNetworkClientError(val message: String?)
class AuthNetworkClientResult(val byClientJwt: String?, val error: AuthNetworkClientError? = null)
