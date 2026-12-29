package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

internal data class LinuxHelperBrokerResponse(val requestId: String, val result: JSONObject)

internal fun handleLinuxHelperResponse(
    frame: JSONObject,
    ready: CompletableFuture<Unit>,
    pending: ConcurrentHashMap<String, CompletableFuture<LinuxHelperBrokerResponse>>,
) {
    checkLinuxHelperResponseReady(ready)
    val requestId = linuxHelperResponseId(frame)
    val responseFuture = pending[requestId] ?: return
    val ok = frame.opt("ok")
    if (ok !is Boolean) {
        throw LinuxHelperBrokerException("Linux helper response has no status")
    }
    if (!ok) {
        responseFuture.completeExceptionally(parseLinuxHelperErrorResponse(frame))
        return
    }
    val result = parseLinuxHelperSuccessResponse(frame)
    responseFuture.complete(LinuxHelperBrokerResponse(requestId, result))
}

private fun checkLinuxHelperResponseReady(ready: CompletableFuture<Unit>) {
    if (!ready.isDone || ready.isCompletedExceptionally) {
        throw LinuxHelperBrokerException("Linux helper returned a response before readiness")
    }
}

private fun linuxHelperResponseId(frame: JSONObject): String {
    val requestId = frame.optString("requestId")
    if (!isLeaseId(requestId)) throw LinuxHelperBrokerException("Linux helper returned an invalid request identity")
    return requestId
}
