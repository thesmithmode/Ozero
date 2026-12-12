package com.bringyour.sdk

class Id
class AccountWallet(val walletAddress: String?, val walletId: Id?)
class AccountWalletsList(private vararg val entries: AccountWallet?) {
    fun len() = entries.size.toLong()
    fun get(index: Long) = entries[index.toInt()]
}

class WalletViewController : Sub {
    var wallets: AccountWalletsList? = null
    var onFetch: () -> Unit = {}
    var onAdd: (String, String) -> Unit = { _, _ -> }
    var onUpdate: (Id) -> Unit = {}
    var listener: AccountWalletsListener? = null
    var releases = 0
    var unpaidListener: UnpaidByteCountListener? = null
    var starts = 0
    var statsRequests = 0
    var failStats = false
    var failClose = false

    fun addUnpaidByteCountListener(next: UnpaidByteCountListener): Sub {
        unpaidListener = next
        return Sub { unpaidListener = null }
    }

    fun start() {
        starts++
    }

    fun fetchTransferStats() {
        statsRequests++
        check(!failStats)
    }

    fun addAccountWalletsListener(next: AccountWalletsListener): Sub {
        check(listener == null)
        listener = next
        return Sub {
            listener = null
            releases++
        }
    }

    fun fetchAccountWallets() = onFetch()
    fun addExternalWallet(address: String, chain: String) = onAdd(address, chain)
    fun updatePayoutWallet(id: Id) = onUpdate(id)
    override fun close() {
        unpaidListener = null
        check(!failClose)
        listener = null
    }
}
