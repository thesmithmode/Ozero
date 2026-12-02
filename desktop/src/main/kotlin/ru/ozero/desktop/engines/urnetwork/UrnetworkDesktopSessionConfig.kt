package ru.ozero.desktop.engines.urnetwork

import org.json.JSONException
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Validated, in-memory inputs for the official URnetwork host service's start request.
 *
 * The client JWT must come from URnetwork's authenticated client flow. The network-space JSON,
 * instance ID, and app version are runtime/bootstrap values; the UI must not ask the user to
 * invent them. The host runtime owns the short-lived mTLS material and does not accept it here.
 * This type is intentionally not serializable or persistable.
 */
class UrnetworkDesktopSessionConfig private constructor(
    private val clientJwt: String,
    private val networkSpaceJson: String,
    private val instanceId: String,
    private val appVersion: String,
) {
    /** Values are exposed only to the in-process runtime adapter. Never log or persist them. */
    internal fun clientJwtForRuntime(): String = clientJwt

    internal fun networkSpaceJsonForRuntime(): String = networkSpaceJson

    internal fun instanceIdForRuntime(): String = instanceId

    internal fun appVersionForRuntime(): String = appVersion

    override fun toString(): String =
        "UrnetworkDesktopSessionConfig(clientJwt=<redacted>, networkSpaceJson=<redacted>, " +
            "instanceId=<redacted>, appVersion=<redacted>)"

    companion object {
        private val REQUIRED_FIELDS = setOf("clientJwt", "networkSpaceJson", "instanceId", "appVersion")

        /**
         * Strictly validates the app-internal start payload. Diagnostics contain field names only,
         * never input values or parser exception details that could echo the credential.
         */
        fun validate(json: String?): Validation {
            if (json.isNullOrBlank()) return missing(REQUIRED_FIELDS)

            val payload = try {
                JSONObject(json)
            } catch (_: JSONException) {
                return Validation.Rejected(
                    Diagnostic(
                        code = DiagnosticCode.INVALID_JSON,
                        message =
                        "URnetwork config is not valid JSON. " +
                            "Sign in through the official URnetwork flow and retry.",
                    ),
                )
            } catch (_: RuntimeException) {
                return Validation.Rejected(
                    Diagnostic(
                        code = DiagnosticCode.INVALID_JSON,
                        message =
                        "URnetwork config is not valid JSON. " +
                            "Sign in through the official URnetwork flow and retry.",
                    ),
                )
            }

            if (payload.keys().asSequence().any { it !in REQUIRED_FIELDS }) {
                return Validation.Rejected(
                    Diagnostic(
                        code = DiagnosticCode.UNKNOWN_FIELD,
                        message =
                        "URnetwork config contains an unsupported field. " +
                            "Recreate it through the official desktop auth/runtime flow.",
                    ),
                )
            }

            val missingFields = REQUIRED_FIELDS.filterTo(linkedSetOf()) { field ->
                !payload.has(field) ||
                    payload.opt(field) == JSONObject.NULL ||
                    (payload.opt(field) is String && (payload.optString(field).isBlank()))
            }
            if (missingFields.isNotEmpty()) return missing(missingFields)

            val clientJwt = payload.opt("clientJwt") as? String
                ?: return invalidField("clientJwt", "Authenticated URnetwork client credentials are required.")
            val networkSpaceJson = payload.opt("networkSpaceJson") as? String
                ?: return invalidField("networkSpaceJson", "URnetwork runtime bootstrap data is unavailable.")
            val instanceId = payload.opt("instanceId") as? String
                ?: return invalidField("instanceId", "URnetwork runtime bootstrap data is unavailable.")
            val appVersion = payload.opt("appVersion") as? String
                ?: return invalidField("appVersion", "URnetwork runtime bootstrap data is unavailable.")

            if (!isSingleLineToken(clientJwt, MAX_CLIENT_JWT_LENGTH)) {
                return invalidField("clientJwt", "The authenticated URnetwork client credential has an invalid format.")
            }
            if (networkSpaceJson.toByteArray(StandardCharsets.UTF_8).size > MAX_NETWORK_SPACE_JSON_LENGTH ||
                !isValidNetworkSpaceJson(networkSpaceJson)
            ) {
                return invalidField("networkSpaceJson", "URnetwork runtime bootstrap data is invalid.")
            }
            if (!isIdentifier(instanceId, MAX_INSTANCE_ID_LENGTH)) {
                return invalidField("instanceId", "URnetwork runtime bootstrap data is invalid.")
            }
            if (!isIdentifier(appVersion, MAX_APP_VERSION_LENGTH)) {
                return invalidField("appVersion", "URnetwork runtime bootstrap data is invalid.")
            }

            return Validation.Ready(
                UrnetworkDesktopSessionConfig(clientJwt, networkSpaceJson, instanceId, appVersion),
            )
        }

        private fun missing(fields: Set<String>): Validation.Rejected {
            val authMissing = "clientJwt" in fields
            val names = fields.sorted().joinToString()
            val message = if (authMissing) {
                "URnetwork needs an authenticated client JWT (`clientJwt`); obtain it through the official " +
                    "URnetwork auth flow. " +
                    "The host runtime must also provide its network-space JSON, instance ID, and app version."
            } else {
                "URnetwork runtime bootstrap is incomplete; the official host runtime must provide: $names."
            }
            return Validation.Rejected(
                Diagnostic(
                    code =
                    if (authMissing) DiagnosticCode.MISSING_AUTH_FIELDS else DiagnosticCode.MISSING_RUNTIME_FIELDS,
                    message = message,
                    missingAuthenticationFields = if (authMissing) listOf("clientJwt") else emptyList(),
                    missingRuntimeFields = fields.filter { it != "clientJwt" }.sorted(),
                ),
            )
        }

        private fun invalidField(field: String, message: String): Validation.Rejected =
            Validation.Rejected(
                Diagnostic(
                    code = DiagnosticCode.INVALID_FIELD,
                    message = "$message Invalid field: $field.",
                    invalidFields = listOf(field),
                ),
            )

        /**
         * The pinned SDK importer dereferences both `key` and `values` after JSON decoding. Keep
         * the envelope strict enough to avoid nil-field panics, while leaving the evolving values
         * object open so newer SDK fields remain forward-compatible.
         */
        private fun isValidNetworkSpaceJson(value: String): Boolean {
            return try {
                val export = JSONObject(value)
                val key = export.optJSONObject("key") ?: return false
                if (export.optJSONObject("values") == null) return false
                val hostName = key.opt("host_name") as? String ?: return false
                if (hostName.isBlank()) return false

                // An omitted, null, or empty env_name follows the SDK's `main` default. If supplied,
                // it must have the string type expected by the SDK's typed decoder.
                val envName = key.opt("env_name")
                envName == null || envName == JSONObject.NULL || envName is String
            } catch (_: JSONException) {
                false
            } catch (_: RuntimeException) {
                false
            }
        }

        private fun isSingleLineToken(value: String, maxLength: Int): Boolean =
            value.isNotBlank() && value.length <= maxLength && value.none { it.isWhitespace() || it.isISOControl() }

        private fun isIdentifier(value: String, maxLength: Int): Boolean =
            value.isNotBlank() && value.length <= maxLength && value.none { it.isISOControl() }

        private const val MAX_CLIENT_JWT_LENGTH = 16_384
        private const val MAX_NETWORK_SPACE_JSON_LENGTH = 1_048_576
        private const val MAX_INSTANCE_ID_LENGTH = 256
        private const val MAX_APP_VERSION_LENGTH = 128
    }

    sealed interface Validation {
        data class Ready(val config: UrnetworkDesktopSessionConfig) : Validation
        data class Rejected(val diagnostic: Diagnostic) : Validation
    }

    enum class DiagnosticCode {
        INVALID_JSON,
        UNKNOWN_FIELD,
        MISSING_AUTH_FIELDS,
        MISSING_RUNTIME_FIELDS,
        INVALID_FIELD,
    }

    data class Diagnostic(
        val code: DiagnosticCode,
        val message: String,
        val missingAuthenticationFields: List<String> = emptyList(),
        val missingRuntimeFields: List<String> = emptyList(),
        val invalidFields: List<String> = emptyList(),
    ) {
        /** Validation alone never means a runtime is present or that a tunnel can be started. */
        val canStart: Boolean = false
    }
}

/**
 * Combines optional payload validation with the packaged host tunnel capabilities.
 */
object UrnetworkDesktopAvailability {
    enum class Code {
        HOST_RUNTIME_READY,
        HOST_RUNTIME_MISSING,
        UNSUPPORTED_PLATFORM,
        INVALID_CONFIG,
        MISSING_AUTH_FIELDS,
        MISSING_RUNTIME_FIELDS,
    }

    data class Diagnostic(
        val code: Code,
        val target: String,
        val message: String,
        val missingAuthenticationFields: List<String> = emptyList(),
        val missingRuntimeFields: List<String> = emptyList(),
    ) {
        val available: Boolean = code == Code.HOST_RUNTIME_READY
    }

    /** Returns a redacted reason. It never echoes config contents, JWTs, or SDK bootstrap JSON. */
    fun diagnose(
        configJson: String?,
        osName: String = System.getProperty("os.name") ?: "unknown",
        osArch: String = System.getProperty("os.arch") ?: "unknown",
    ): Diagnostic {
        val normalizedOs = osName.lowercase(java.util.Locale.ROOT)
        val normalizedArch = osArch.lowercase(java.util.Locale.ROOT)
        val target = when {
            normalizedOs.startsWith("windows") && normalizedArch in X64_ARCHITECTURES -> "Windows x86_64"
            normalizedOs.startsWith("linux") && normalizedArch in X64_ARCHITECTURES -> "Linux x86_64"
            else -> "$osName $osArch"
        }
        if (target != "Windows x86_64" && target != "Linux x86_64") {
            return Diagnostic(
                code = Code.UNSUPPORTED_PLATFORM,
                target = target,
                message =
                "URnetwork desktop is unsupported on $target; the supported targets are " +
                    "Linux x86_64 and Windows x86_64.",
                missingRuntimeFields = listOf("supported Linux/Windows host runtime"),
            )
        }

        if (configJson == null) {
            return Diagnostic(
                code = Code.HOST_RUNTIME_READY,
                target = target,
                message = "URnetwork can connect on $target after visible terms acceptance.",
            )
        }
        return when (val validation = UrnetworkDesktopSessionConfig.validate(configJson)) {
            is UrnetworkDesktopSessionConfig.Validation.Ready -> Diagnostic(
                code = Code.HOST_RUNTIME_READY,
                target = target,
                message = "URnetwork host runtime is available on $target.",
            )
            is UrnetworkDesktopSessionConfig.Validation.Rejected -> {
                val parsed = validation.diagnostic
                val code = when (parsed.code) {
                    UrnetworkDesktopSessionConfig.DiagnosticCode.INVALID_JSON,
                    UrnetworkDesktopSessionConfig.DiagnosticCode.UNKNOWN_FIELD,
                    UrnetworkDesktopSessionConfig.DiagnosticCode.INVALID_FIELD -> Code.INVALID_CONFIG
                    UrnetworkDesktopSessionConfig.DiagnosticCode.MISSING_AUTH_FIELDS -> Code.MISSING_AUTH_FIELDS
                    UrnetworkDesktopSessionConfig.DiagnosticCode.MISSING_RUNTIME_FIELDS -> Code.MISSING_RUNTIME_FIELDS
                }
                Diagnostic(
                    code = code,
                    target = target,
                    message = parsed.message,
                    missingAuthenticationFields = parsed.missingAuthenticationFields,
                    missingRuntimeFields = parsed.missingRuntimeFields,
                )
            }
        }
    }

    private val X64_ARCHITECTURES = setOf("x86_64", "amd64")
}
