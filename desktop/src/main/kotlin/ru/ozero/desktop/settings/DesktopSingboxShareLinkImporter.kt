package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.EnterpriseVpnConfig
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxsubscription.parser.Base64BundleParser
import ru.ozero.singboxsubscription.parser.RawShareLinksParser

internal data class DesktopImportedSingboxProfile(
    val name: String,
    val profile: SingboxDesktopProfile,
)

internal data class DesktopSingboxShareImportResult(
    val profiles: List<DesktopImportedSingboxProfile>,
    val skippedUnsupportedCount: Int,
)

internal class DesktopSingboxShareImportException(
    val errorCode: String,
    message: String,
) : IllegalArgumentException(message)

internal object DesktopSingboxShareLinkImporter {
    fun parse(text: String): DesktopSingboxShareImportResult {
        validateInput(text)

        var rejectedModern = 0
        val beans = try {
            Base64BundleParser.parse(text) { rejectedModern++ }.ifEmpty {
                RawShareLinksParser.parse(text) { rejectedModern++ }
            }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("sing-box", "Parse sing-box share link", failure)
            throw DesktopSingboxShareImportException(ERROR_INVALID, "Не удалось разобрать текст профиля.")
        }
        if (beans.isEmpty()) {
            throw DesktopSingboxShareImportException(ERROR_UNSUPPORTED, "Не найдены поддерживаемые серверы.")
        }
        if (beans.size > MAX_PROFILES) {
            throw DesktopSingboxShareImportException(
                ERROR_TOO_MANY,
                "За один раз можно импортировать не более $MAX_PROFILES серверов.",
            )
        }

        if (beans.any { it is ManualProfileBean }) {
            val imported = try {
                val bean = beans.single()
                val (label, json) = manualProfile(bean)
                val profile = SingboxDesktopProfile.parse(json)
                DesktopImportedSingboxProfile(label, profile)
            } catch (_: Exception) {
                throw DesktopSingboxShareImportException(ERROR_INVALID, "Проверьте параметры ручного профиля.")
            }
            return DesktopSingboxShareImportResult(listOf(imported), 0)
        }

        if (beans.any { (it as? StandardV2RayBean)?.allowInsecure == true }) {
            throw DesktopSingboxShareImportException(
                ERROR_INSECURE_TLS,
                "Ссылка отключает проверку TLS-сертификата. Такой профиль не импортирован.",
            )
        }

        val supportedBeans = beans.mapNotNull { bean ->
            ConfigBuilder.supportedCanonicalBean(bean)?.let { bean to it }
        }
        val skippedUnsupportedCount = rejectedModern + beans.size - supportedBeans.size
        val profiles = try {
            supportedBeans.asSequence()
                .map { (bean, canonical) ->
                    val config = ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
                        selected = canonical,
                        wrappers = emptyList(),
                        socksPort = DESKTOP_SOCKS_PORT,
                        ipv6Enabled = false,
                    )
                    val profile = parseDesktopProfile(config)
                    val name = bean.displayName()
                        .filter { it >= ' ' && it.code != 0x7f }
                        .take(MAX_PROFILE_NAME_LENGTH)
                        .ifBlank { "${bean.serverAddress}:${bean.serverPort}" }
                    DesktopImportedSingboxProfile(name, profile)
                }
                .distinctBy { it.profile.sourceJson }
                .toList()
        } catch (failure: DesktopSingboxShareImportException) {
            throw failure
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("sing-box", "Decode sing-box share link", failure)
            throw DesktopSingboxShareImportException(
                ERROR_UNSUPPORTED,
                "Не удалось преобразовать сервер в desktop-профиль sing-box.",
            )
        }
        if (profiles.isEmpty()) {
            throw DesktopSingboxShareImportException(
                ERROR_UNSUPPORTED,
                "Не найдены серверы, поддерживаемые desktop-версией sing-box.",
            )
        }
        return DesktopSingboxShareImportResult(profiles, skippedUnsupportedCount)
    }

    private fun validateInput(text: String) {
        if (text.isBlank()) {
            throw DesktopSingboxShareImportException(ERROR_EMPTY, "Вставьте одну или несколько ссылок sing-box.")
        }
        if (text.length > MAX_INPUT_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_INPUT_BYTES) {
            throw DesktopSingboxShareImportException(ERROR_TOO_LARGE, "Текст профиля превышает допустимый размер.")
        }
    }

    private fun manualProfile(bean: AbstractBean): Pair<String, String> = when (bean) {
        is EnterpriseVpnBean -> bean.serverName to EnterpriseVpnConfig.profile(bean)
        is LocalProxyBean -> (if (bean.protocol == "tor") "Tor" else "Psiphon") to bean.toJson()
        else -> error("Unsupported manual profile")
    }

    private fun parseDesktopProfile(config: String): SingboxDesktopProfile =
        try {
            SingboxDesktopProfile.parse(config)
        } catch (_: IllegalArgumentException) {
            throw DesktopSingboxShareImportException(
                ERROR_UNSUPPORTED,
                "Этот сервер несовместим с desktop-версией sing-box.",
            )
        }

    private const val MAX_INPUT_BYTES = 256 * 1024
    private const val MAX_PROFILES = 50
    private const val MAX_PROFILE_NAME_LENGTH = 256
    private const val DESKTOP_SOCKS_PORT = 10_818

    private const val ERROR_EMPTY = "empty"
    private const val ERROR_TOO_LARGE = "too_large"
    private const val ERROR_INVALID = "invalid"
    private const val ERROR_UNSUPPORTED = "unsupported"
    private const val ERROR_TOO_MANY = "too_many"
    private const val ERROR_INSECURE_TLS = "insecure_tls"
}

/** Parse and validate the entire group before atomically replacing the subscription store. */
internal fun importDesktopManualSingboxGroup(
    store: DesktopSubscriptionStore,
    groups: List<DesktopSubscriptionGroup>,
    name: String,
    links: String,
): List<DesktopSubscriptionGroup> {
    val profiles = DesktopSingboxShareLinkImporter.parse(links).profiles
    val id = DesktopSubscriptionStore.newGroupId()
    val group = DesktopSubscriptionGroup(
        id = id,
        name = name.trim().ifEmpty { "Ozero-${groups.size + 1}" },
        url = "",
        autoUpdate = false,
        userOrder = groups.size,
        serverCount = profiles.size,
        profiles = profiles.map { profile ->
            DesktopSubscriptionProfile(
                id = DesktopSubscriptionStore.profileId(id, profile.profile.sourceJson),
                name = profile.name,
                profileJson = profile.profile.sourceJson,
            )
        },
    )
    return (groups + group).also(store::save)
}
