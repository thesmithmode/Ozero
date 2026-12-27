package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.SecureRandom
import java.util.UUID
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopPrivateFiles
import ru.ozero.desktop.settings.setOwnerOnlyAcl

internal class UrnetworkDesktopAuthBootstrapper(
    private val nativeApi: UrnetworkNativeApi,
    private val storageDirectory: Path,
    private val appVersion: String,
    private val authTimeoutMillis: Long = TimeUnit.SECONDS.toMillis(AUTH_TIMEOUT_SECONDS),
    private val vault: UrnetworkCredentialVault = urnetworkCredentialVault(storageDirectory),
    private val randomName: () -> String = ::newNetworkName,
) {
    fun bootstrap(controlPinsJson: String? = null): BootstrapResult {
        Files.createDirectories(storageDirectory)
        DesktopPrivateFiles.restrictOwnedDirectory(storageDirectory)
        if ("posix" !in storageDirectory.fileSystem.supportedFileAttributeViews()) setOwnerOnlyAcl(storageDirectory)
        val path = storageDirectory.toAbsolutePath().toString()
        val manager = if (controlPinsJson == null) {
            nativeApi.urnet_new_network_space_manager(path)
        } else {
            nativeApi.urnet_ozero_new_pinned_network_space_manager(path, controlPinsJson)
        }
        check(manager != 0L) { "URnetwork network-space manager could not be created" }
        var space = 0L
        var activeSpaceSet = false
        try {
            space = nativeApi.urnet_network_space_manager_update_network_space_values(
                manager,
                NETWORK_SPACE_KEY.toString(),
                NETWORK_SPACE_VALUES.toString(),
            )
            check(space != 0L) { "URnetwork network space could not be initialized" }
            if (controlPinsJson != null) {
                check(nativeApi.urnet_ozero_set_control_pins(space, controlPinsJson) != 0.toByte()) {
                    "URnetwork control-plane pin installation failed"
                }
            }
            nativeApi.urnet_network_space_manager_set_active_network_space(manager, space)
            activeSpaceSet = true
            val api = nativeApi.urnet_network_space_get_api(space)
            check(api != 0L) { "URnetwork authentication API is unavailable" }
            val clientJwt = try {
                credentials(api)
            } finally {
                nativeApi.urnet_release(api)
            }
            val config = validatedSessionConfig(clientJwt)
            return BootstrapResult(manager, space, config)
        } catch (failure: Throwable) {
            val resources = mutableListOf<AutoCloseable>()
            if (activeSpaceSet) {
                resources += AutoCloseable {
                    nativeApi.urnet_network_space_manager_set_active_network_space(manager, 0L)
                }
            }
            if (space != 0L) {
                resources += NativeStartupHandle(nativeApi, space, nativeApi::urnet_network_space_close)
            }
            resources += NativeStartupHandle(nativeApi, manager, nativeApi::urnet_network_space_manager_close)
            resources += AutoCloseable { nativeApi.urnet_free_memory() }
            val cleanup = SequentialStartupCleanup(resources)
            try {
                cleanup.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw UrnetworkStartupCleanupException(failure, cleanup)
            }
            throw failure
        }
    }

    private fun credentials(api: Long): String = synchronized(CREDENTIAL_LOCK) {
        val cacheKey = storageDirectory.toAbsolutePath().normalize()
        var record = try {
            vault.load()?.let { JSONObject(String(it, Charsets.UTF_8)) }
        } catch (failure: UrnetworkVaultUnavailable) {
            val cached = AUTHORIZED[cacheKey]?.let(::JSONObject) ?: throw failure
            val client = cached.optString("clientJwt").takeIf(String::isNotBlank) ?: throw failure
            cached.optString("byJwt").takeIf(String::isNotBlank)?.let { nativeApi.urnet_api_set_by_jwt(api, it) }
            return@synchronized client
        }
        if (record == null) {
            val legacy = storageDirectory.resolve(IDENTITY_FILE)
            val hasLegacy = Files.exists(legacy, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            val identity = if (hasLegacy) DeviceIdentity.loadLegacy(legacy) else DeviceIdentity.generate()
            record = JSONObject().put("identity", Base64.getEncoder().encodeToString(identity.encode()))
                .put("signupAllowed", !hasLegacy)
            saveRecord(record)
            if (hasLegacy) Files.delete(legacy)
        } else {
            // Old draft records may contain session data; never write it back.
            if (listOf("byJwt", "clientJwt", "networkSpaceJson", "instanceId", "appVersion").any(record::has)) {
                saveRecord(record)
            }
        }
        val stored = record
        val cached = AUTHORIZED[cacheKey]?.let(::JSONObject)
        if (cached != null &&
            cached.optString("identity") == stored.optString("identity") &&
            cached.optString("clientId") == stored.optString("clientId")
        ) {
            cached.optString("clientJwt").takeIf(String::isNotBlank)?.let {
                cached.optString("byJwt").takeIf(String::isNotBlank)?.let { token ->
                    nativeApi.urnet_api_set_by_jwt(api, token)
                }
                return@synchronized it
            }
        }
        val identity = DeviceIdentity.decode(Base64.getDecoder().decode(stored.getString("identity")))
        val byJwt = authenticateNetwork(api, identity, stored.optBoolean("signupAllowed", false)) {
            stored.put("signupAllowed", false)
            saveRecord(stored)
        }
        if (stored.optBoolean("signupAllowed", false)) {
            stored.put("signupAllowed", false)
            saveRecord(stored)
        }
        nativeApi.urnet_api_set_by_jwt(api, byJwt)
        val clientId = stored.optString("clientId").takeIf(String::isNotBlank)
        val clientJwt = if (clientId != null) {
            acquireClientJwt(api, clientId)
        } else {
            registerClient(api, stored)
        }
        AUTHORIZED[cacheKey] = JSONObject().put("identity", stored.getString("identity"))
            .put("clientId", stored.getString("clientId")).put("byJwt", byJwt).put("clientJwt", clientJwt).toString()
        clientJwt
    }

    private fun saveRecord(record: JSONObject) {
        val durable = JSONObject()
        listOf("identity", "signupAllowed", "clientId", "pendingRegistration").forEach { key ->
            if (record.has(key)) durable.put(key, record.get(key))
        }
        vault.save(durable.toString().toByteArray(Charsets.UTF_8))
    }

    private fun registrationCall(call: (PointerByReference) -> Pointer?): String {
        val error = PointerByReference()
        val result = call(error)
        val detail = UrnetworkNativeLibrary.takeString(nativeApi, error.value)
        val value = UrnetworkNativeLibrary.takeString(nativeApi, result)
        if (detail != null || value.isNullOrBlank()) {
            throw IllegalStateException(authMessage(UrnetworkAuthAction.CLIENT, UrnetworkAuthCategory.UNAVAILABLE))
        }
        return value
    }

    private fun registerClient(api: Long, record: JSONObject): String {
        val endpoint = registrationCall { nativeApi.urnet_ozero_registration_endpoint(api, it) }
        var pending = record.optJSONObject("pendingRegistration")
        if (pending == null) {
            fun nonce(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val request = JSONObject().put("schema", "urnetwork-client-registration-v1")
                .put("registration_id", nonce()).put("scope_sha256", nonce())
                .put("description", DEVICE_DESCRIPTION).put("device_spec", DEVICE_SPEC)
            pending = JSONObject().put("endpoint", endpoint).put("request", request)
            record.put("pendingRegistration", pending)
            saveRecord(record)
        }
        val operation = requireNotNull(pending)
        check(operation.getString("endpoint") == endpoint) { "URnetwork client registration endpoint changed" }
        check(!operation.optBoolean("blocked", false)) { "URnetwork client registration requires recovery" }
        val error = PointerByReference()
        val result = nativeApi.urnet_ozero_register_client(
            api, operation.getJSONObject("request").toString(), authTimeoutMillis.coerceIn(1L, 300_000L), error,
        )
        val outcome = UrnetworkNativeLibrary.takeString(nativeApi, error.value)
        val response = UrnetworkNativeLibrary.takeString(nativeApi, result)
        if (outcome != null || response == null) {
            if (outcome != "transient") {
                operation.put("blocked", true)
                saveRecord(record)
            }
            throw IllegalStateException(authMessage(UrnetworkAuthAction.CLIENT, UrnetworkAuthCategory.UNAVAILABLE))
        }
        val token: String
        val id: String
        try {
            val payload = parseAuthResponse(response, UrnetworkAuthAction.CLIENT)
            token = parseClientCredential(response)
            id = payload.optString("client_id")
            val parsed = UUID.fromString(id)
            require(parsed.toString() == id.lowercase() && parsed != UUID(0, 0))
        } catch (failure: IllegalStateException) {
            operation.put("blocked", true)
            saveRecord(record)
            throw failure
        } catch (failure: IllegalArgumentException) {
            operation.put("blocked", true)
            saveRecord(record)
            throw IllegalStateException("URnetwork client registration returned an invalid identity", failure)
        }
        record.put("clientId", id)
        record.remove("pendingRegistration")
        saveRecord(record)
        return token
    }

    private fun validatedSessionConfig(clientJwt: String): UrnetworkDesktopSessionConfig {
        val instanceId = UrnetworkNativeLibrary.takeString(nativeApi, nativeApi.urnet_new_id())
            ?.takeIf(String::isNotBlank)
            ?: throw IllegalStateException("URnetwork could not allocate a device instance ID")
        val networkSpaceJson = JSONObject()
            .put("key", NETWORK_SPACE_KEY)
            .put("values", NETWORK_SPACE_VALUES)
            .toString()
        val validated = UrnetworkDesktopSessionConfig.validate(
            JSONObject()
                .put("clientJwt", clientJwt)
                .put("networkSpaceJson", networkSpaceJson)
                .put("instanceId", instanceId)
                .put("appVersion", appVersion)
                .toString(),
        )
        return (validated as? UrnetworkDesktopSessionConfig.Validation.Ready)?.config
            ?: throw IllegalStateException("URnetwork bootstrap returned invalid runtime fields")
    }

    private fun requestWalletChallenge(api: Long, address: String): String {
        val request = JSONObject().put("wallet_address", address).put("blockchain", WALLET_BLOCKCHAIN)
        val response = callAuth(UrnetworkAuthAction.CHALLENGE) { callback, context ->
            nativeApi.urnet_api_auth_wallet_challenge(api, request.toString(), callback, context)
        }
        val payload = parseAuthResponse(response, UrnetworkAuthAction.CHALLENGE)
        check(payload.optJSONObject("error") == null) {
            authMessage(UrnetworkAuthAction.CHALLENGE, UrnetworkAuthCategory.REJECTED)
        }
        // The SDK expects the exact server-issued text, including whitespace and line breaks.
        return (payload.opt("message_template") as? String)?.takeIf(String::isNotBlank)
            ?: throw IllegalStateException(
                authMessage(UrnetworkAuthAction.CHALLENGE, UrnetworkAuthCategory.INVALID_RESPONSE),
            )
    }

    private fun authenticateNetwork(
        api: Long,
        identity: DeviceIdentity,
        allowSignup: Boolean,
        beforeSignup: () -> Unit,
    ): String {
        val loginMessage = requestWalletChallenge(api, identity.walletAddress)
        val loginProof = identity.walletAuth(loginMessage)
        loginWallet(api, loginProof)?.let { return it }
        check(allowSignup) { "URnetwork existing identity could not be authenticated" }

        // Login consumes its challenge even for an unbound wallet. A challenge failure
        // must stop here before either wallet signup or the legacy guest fallback.
        val createMessage = requestWalletChallenge(api, identity.walletAddress)
        check(createMessage != loginMessage) { "URnetwork wallet challenge was already used" }
        val createProof = identity.walletAuth(createMessage)
        beforeSignup()
        return createWalletNetwork(api, createProof)
    }

    private fun loginWallet(api: Long, walletAuth: JSONObject): String? {
        val loginResult = callAuth(UrnetworkAuthAction.LOGIN) { callback, context ->
            nativeApi.urnet_api_auth_login(
                api,
                JSONObject().put("wallet_auth", walletAuth).toString(),
                callback,
                context,
            )
        }
        val login = parseAuthResponse(loginResult, UrnetworkAuthAction.LOGIN)
        login.optJSONObject("error")?.let {
            throw IllegalStateException(authMessage(UrnetworkAuthAction.LOGIN, UrnetworkAuthCategory.REJECTED))
        }
        login.optJSONObject("network")?.credential("by_jwt")?.let { return it }
        check(login.has("wallet_auth")) { "URnetwork wallet sign-in did not return a network credential" }
        return null
    }

    private fun createWalletNetwork(api: Long, walletAuth: JSONObject): String {
        val createResult = callAuth(UrnetworkAuthAction.CREATE) { callback, context ->
            nativeApi.urnet_api_network_create(
                api,
                JSONObject()
                    .put("network_name", randomName())
                    .put("terms", true)
                    .put("wallet_auth", walletAuth)
                    .toString(),
                callback,
                context,
            )
        }
        val create = parseAuthResponse(createResult, UrnetworkAuthAction.CREATE)
        create.optJSONObject("error")?.let {
            throw IllegalStateException(authMessage(UrnetworkAuthAction.CREATE, UrnetworkAuthCategory.REJECTED))
        }
        return create.optJSONObject("network")?.credential("by_jwt")
            ?: throw IllegalStateException("URnetwork network creation returned no credential")
    }

    private fun acquireClientJwt(api: Long, clientId: String): String {
        val response = callAuth(UrnetworkAuthAction.CLIENT) { callback, context ->
            nativeApi.urnet_api_auth_network_client(
                api,
                JSONObject()
                    .put("description", DEVICE_DESCRIPTION)
                    .put("device_spec", DEVICE_SPEC)
                    .put("client_id", clientId)
                    .toString(),
                callback,
                context,
            )
        }
        val payload = parseAuthResponse(response, UrnetworkAuthAction.CLIENT)
        if (payload.has("client_id")) {
            check(payload.optString("client_id") == clientId) {
                "URnetwork client identity changed"
            }
        }
        return parseClientCredential(response)
    }

    private fun parseClientCredential(response: String): String {
        val payload = parseAuthResponse(response, UrnetworkAuthAction.CLIENT)
        payload.optJSONObject("error")?.let {
            throw IllegalStateException(authMessage(UrnetworkAuthAction.CLIENT, UrnetworkAuthCategory.REJECTED))
        }
        return payload.credential("by_client_jwt")
            ?: throw IllegalStateException("URnetwork client authentication returned no credential")
    }

    private fun authMessage(action: UrnetworkAuthAction, category: UrnetworkAuthCategory): String =
        UrnetworkAuthDiagnostic(action, category).safeMessage()

    private fun parseAuthResponse(response: String, action: UrnetworkAuthAction): JSONObject = try {
        JSONObject(response)
    } catch (_: org.json.JSONException) {
        throw IllegalStateException(
            UrnetworkAuthDiagnostic(action, UrnetworkAuthCategory.INVALID_RESPONSE).safeMessage(),
        )
    }

    private fun callAuth(
        action: UrnetworkAuthAction,
        invoke: (UrnetworkNativeApi.AuthCallback, Pointer) -> Unit,
    ): String {
        val token = NEXT_TOKEN.incrementAndGet()
        val response = CompletableFuture<AuthResponse>()
        PENDING[token] = response
        val reply = try {
            invoke(AUTH_CALLBACK, Pointer.createConstant(token))
            response.get(authTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw AuthTransportException(UrnetworkAuthDiagnostic(action, UrnetworkAuthCategory.TIMEOUT).safeMessage())
        } finally {
            PENDING.remove(token)
        }
        return reply.requireJson(action)
    }

    private fun AuthResponse.requireJson(action: UrnetworkAuthAction): String {
        if (error != null) {
            val diagnostic = classifyUrnetworkAuthFailure(action, error)
            // An explicit bad request is a rejection. Transport failures must not create another network.
            if (error.startsWith("400 ")) throw IllegalStateException(diagnostic.safeMessage())
            throw AuthTransportException(diagnostic.safeMessage())
        }
        return json?.takeIf(String::isNotBlank) ?: throw IllegalStateException(
            UrnetworkAuthDiagnostic(action, UrnetworkAuthCategory.INVALID_RESPONSE).safeMessage(),
        )
    }

    private data class AuthResponse(val json: String?, val error: String?)

    private class AuthTransportException(message: String) : IllegalStateException(message)

    private fun JSONObject.credential(key: String): String? = (opt(key) as? String)?.takeIf(String::isNotBlank)

    internal data class BootstrapResult(
        val managerHandle: Long,
        val networkSpaceHandle: Long,
        val config: UrnetworkDesktopSessionConfig,
    )

    private class DeviceIdentity private constructor(
        private val keyPair: KeyPair,
    ) {
        val walletAddress: String = run {
            val publicEncoded = keyPair.public.encoded
            require(publicEncoded.size >= ED25519_PUBLIC_KEY_BYTES) { "Invalid desktop Ed25519 public key" }
            UrnetworkBase58.encode(
                publicEncoded.copyOfRange(publicEncoded.size - ED25519_PUBLIC_KEY_BYTES, publicEncoded.size),
            )
        }

        fun walletAuth(message: String): JSONObject {
            val signature = Signature.getInstance("Ed25519").run {
                initSign(keyPair.private)
                update(message.toByteArray(Charsets.UTF_8))
                Base64.getEncoder().encodeToString(sign())
            }
            return JSONObject()
                .put("wallet_address", walletAddress)
                .put("wallet_message", message)
                .put("wallet_signature", signature)
                .put("blockchain", WALLET_BLOCKCHAIN)
        }

        fun encode(): ByteArray = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(keyPair.private.encoded.size)
                output.write(keyPair.private.encoded)
                output.write(keyPair.public.encoded)
            }
            bytes.toByteArray()
        }

        companion object {
            fun generate() = DeviceIdentity(KeyPairGenerator.getInstance("Ed25519").generateKeyPair())

            fun loadLegacy(path: Path): DeviceIdentity {
                require(Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    "Stored URnetwork identity is not a regular file"
                }
                require(Files.size(path) <= MAX_IDENTITY_FILE_BYTES) { "Stored URnetwork identity is too large" }
                DesktopPrivateFiles.requirePrivateOwnedFile(path)
                return decode(Files.readAllBytes(path))
            }

            fun decode(bytes: ByteArray): DeviceIdentity {
                try {
                    val input = ByteBuffer.wrap(bytes)
                    require(input.remaining() >= Int.SIZE_BYTES) { "Stored URnetwork identity is invalid" }
                    val privateLength = input.int
                    require(privateLength in 1..MAX_KEY_BYTES && input.remaining() > privateLength) {
                        "Stored URnetwork identity is invalid"
                    }
                    val privateBytes = ByteArray(privateLength).also(input::get)
                    val publicBytes = ByteArray(input.remaining()).also(input::get)
                    try {
                        val factory = KeyFactory.getInstance("Ed25519")
                        return DeviceIdentity(
                            KeyPair(
                                factory.generatePublic(X509EncodedKeySpec(publicBytes)),
                                factory.generatePrivate(PKCS8EncodedKeySpec(privateBytes)),
                            ),
                        )
                    } finally {
                        privateBytes.fill(0)
                        publicBytes.fill(0)
                    }
                } finally {
                    bytes.fill(0)
                }
            }
        }
    }

    private companion object {
        // The SDK may call back after timeout. Keep one JNA trampoline alive and pass
        // a unique opaque userData token, never a pointer into per-request storage.
        val CREDENTIAL_LOCK = Any()
        val AUTHORIZED = ConcurrentHashMap<Path, String>()
        val NEXT_TOKEN = AtomicLong(0x1_0000_0000L)
        val PENDING = ConcurrentHashMap<Long, CompletableFuture<AuthResponse>>()
        val AUTH_CALLBACK = UrnetworkNativeApi.AuthCallback { context, json, error ->
            PENDING[Pointer.nativeValue(context)]?.complete(AuthResponse(json, error))
        }
        const val AUTH_TIMEOUT_SECONDS = 30L
        const val DEVICE_DESCRIPTION = "Ozero Desktop"
        const val DEVICE_SPEC = "desktop-x86_64"
        const val IDENTITY_FILE = "device-keypair.bin"
        const val WALLET_BLOCKCHAIN = "solana"
        const val ED25519_PUBLIC_KEY_BYTES = 32
        const val MAX_KEY_BYTES = 4096
        const val MAX_IDENTITY_FILE_BYTES = MAX_KEY_BYTES * 2 + Int.SIZE_BYTES
        val NETWORK_SPACE_KEY = JSONObject().put("host_name", "ur.network").put("env_name", "main")
        val NETWORK_SPACE_VALUES = JSONObject()
            .put("bundled", true)
            .put("net_expose_server_ips", true)
            .put("net_expose_server_host_names", true)
            .put("link_host_name", "ur.io")
            .put("migration_host_name", "bringyour.com")
            .put("wallet", "solana")

        fun newNetworkName(): String = buildString {
            append('n')
            repeat(16) { append("0123456789abcdef".random()) }
        }
    }
}
