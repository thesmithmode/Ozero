package ru.ozero.desktop.vpn.linux

import org.json.JSONObject

private const val PROTOCOL_VERSION = 1
private const val MAX_ERROR_CHARS = 512

private fun hasExactFields(frame: JSONObject, expected: Set<String>): Boolean =
    frame.keys().asSequence().toSet() == expected

internal fun validateLinuxHelperIdentityEvent(
    frame: JSONObject,
    eventName: String,
    metadataName: String,
    expectedUid: () -> Long,
) {
    val uid = frame.integer("uid")
    val expectedEvent = hasExactFields(frame, setOf("event", "version", "uid")) &&
        frame.opt("event") == eventName
    if (!expectedEvent || frame.opt("version") != PROTOCOL_VERSION || uid == null) {
        throw LinuxHelperBrokerException("Linux helper returned invalid $metadataName metadata")
    }
    val expected = try {
        expectedUid()
    } catch (uidFailure: Throwable) {
        throw LinuxHelperBrokerException("Could not verify the Linux helper caller identity", uidFailure)
    }
    if (uid != expected) {
        throw LinuxHelperBrokerException("Linux helper caller identity did not match the desktop user")
    }
}

internal fun parseLinuxHelperLeaseExit(frame: JSONObject): Pair<String, Int> {
    if (!hasExactFields(frame, setOf("event", "leaseId", "exitCode"))) {
        throw LinuxHelperBrokerException("Linux helper returned invalid lease exit metadata")
    }
    val leaseId = frame.optString("leaseId")
    val exitCode = frame.opt("exitCode")
    if (!isLeaseId(leaseId) || exitCode !is Int || exitCode !in -255..255) {
        throw LinuxHelperBrokerException("Linux helper returned invalid lease exit metadata")
    }
    return leaseId to exitCode
}

internal fun parseLinuxHelperErrorResponse(frame: JSONObject): LinuxHelperBrokerException {
    val keys = frame.keys().asSequence().toSet()
    val legacy = keys == setOf("requestId", "ok", "error")
    val structured = keys == setOf("requestId", "ok", "error", "error_code", "error_params")
    if (!legacy && !structured) {
        throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
    }
    val rawError = frame.opt("error") as? String
        ?: throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
    val error = rawError.take(MAX_ERROR_CHARS).replace('\n', ' ').replace('\r', ' ')
    val (code, params) = if (structured) {
        parseLinuxHelperStructuredError(frame)
    } else {
        "HELPER_FAILED" to JSONObject()
    }
    if (code !in HELPER_ERROR_CODES || !hasSafeErrorParams(code, params)) {
        throw LinuxHelperBrokerException("Linux helper returned an unsupported error code")
    }
    val dependency = LinuxHelperDependency.fromCode(code, params) ?: LinuxHelperDependency.fromResponse(error)
    return LinuxHelperBrokerException(
        dependency?.installHint ?: linuxHelperFailureText(code, params),
        missingDependency = dependency,
        errorCode = code,
        conflictInterface = params.opt("interface") as? String,
        conflictOwner = params.opt("owner") as? String,
        handoverManager = params.opt("handoverManager") as? String,
        residualRule = if (code == "ROUTING_POLICY_UNVERIFIED") residualRoutingRule(params) else null,
    )
}

private fun parseLinuxHelperStructuredError(frame: JSONObject): Pair<String, JSONObject> {
    val code = frame.opt("error_code") as? String
        ?: throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
    val params = frame.optJSONObject("error_params")
        ?: throw LinuxHelperBrokerException("Linux helper returned invalid error parameters")
    return code to params
}

internal fun parseLinuxHelperSuccessResponse(frame: JSONObject): JSONObject {
    if (!hasExactFields(frame, setOf("requestId", "ok", "result"))) {
        throw LinuxHelperBrokerException("Linux helper returned an invalid operation result")
    }
    return frame.optJSONObject("result")
        ?: throw LinuxHelperBrokerException("Linux helper returned an invalid operation result")
}
