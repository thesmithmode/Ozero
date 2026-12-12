package com.bringyour.sdk

class Api : AuthApi() {
    var balance: (SubscriptionBalanceCallback) -> Unit = {}
    var points: (GetAccountPointsCallback) -> Unit = {}
    var reliability: (GetNetworkReliabilityCallback) -> Unit = {}
    var referrals: (GetNetworkReferralCodeCallback) -> Unit = {}

    fun subscriptionBalance(callback: SubscriptionBalanceCallback) = balance(callback)
    fun getAccountPoints(callback: GetAccountPointsCallback) = points(callback)
    fun getNetworkReliability(callback: GetNetworkReliabilityCallback) = reliability(callback)
    fun getNetworkReferralCode(callback: GetNetworkReferralCodeCallback) = referrals(callback)
}

class Subscription(val plan: String?, val store: String?)
class SubscriptionBalanceResult(
    val balanceByteCount: Long,
    val openTransferByteCount: Long,
    val startBalanceByteCount: Long,
    val currentSubscription: Subscription?,
)

class AccountPoint(val event: String?, val pointValue: Long)
class AccountPointsList(private vararg val entries: AccountPoint?) {
    fun len() = entries.size.toLong()
    fun get(index: Long) = entries[index.toInt()]
}

class AccountPointsResult(val accountPoints: AccountPointsList?)
class ReliabilityWindow(val meanReliabilityWeight: Double)
class GetNetworkReliabilityResult(val reliabilityWindow: ReliabilityWindow?)
class GetNetworkReferralCodeResult(val totalReferrals: Long)
