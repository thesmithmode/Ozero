package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONObject
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.enginewarp.DoHProvider
import ru.ozero.enginewarp.WarpConfig

/** Non-runtime profile data; never add these values to the privileged INI. */
internal object DesktopWarpProfileMetadata {
    private val fields = setOf("publicKey", "accountLicense", "doHProvider")
    private const val MAX_VALUE_LENGTH = 4096

    fun hasStoredValues(profile: DesktopWarpProfile): Boolean = with(profile.config) {
        publicKey.isNotEmpty() || accountLicense.isNotEmpty() || doHProvider != WarpConfig.DEFAULT_DOH_PROVIDER
    }

    fun encode(profile: DesktopWarpProfile): JSONObject {
        val config = profile.config
        require(validText(config.publicKey) && validText(config.accountLicense)) { "Invalid WARP profile metadata" }
        return JSONObject()
            .put("publicKey", config.publicKey)
            .put("accountLicense", config.accountLicense)
            .put("doHProvider", config.doHProvider.name)
    }

    fun apply(profile: DesktopWarpProfile, metadata: JSONObject): DesktopWarpProfile {
        if (metadata.keys().asSequence().toSet() != fields || fields.any { metadata.opt(it) !is String }) {
            throw IOException("Invalid WARP profile metadata")
        }
        val publicKey = metadata.getString("publicKey")
        val license = metadata.getString("accountLicense")
        val provider = runCatching { DoHProvider.valueOf(metadata.getString("doHProvider")) }.getOrNull()
        if (!validText(publicKey) || !validText(license) || provider == null) {
            throw IOException("Invalid WARP profile metadata")
        }
        return profile.withConfig(
            profile.config.copy(publicKey = publicKey, accountLicense = license, doHProvider = provider),
        )
    }

    private fun validText(value: String): Boolean =
        value.length <= MAX_VALUE_LENGTH && value.none(Char::isISOControl)
}
