package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.EnterpriseVpnConfig
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxfmt.VLESSBean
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
        val result = parseInternal(text, null)
        return DesktopSingboxShareImportResult(result.profiles.map { (it as Imported.Native).value }, result.skipped)
    }

    fun parseManual(text: String, groupId: String): List<DesktopSubscriptionProfile> {
        val occurrences = mutableMapOf<String, Int>()
        return parseInternal(text, groupId).profiles.map { imported ->
            val profile = when (imported) {
                is Imported.Native -> DesktopSubscriptionProfile(
                    id = DesktopSubscriptionStore.profileId(groupId, imported.value.profile.sourceJson),
                    name = imported.value.name,
                    profileJson = imported.value.profile.sourceJson,
                )
                is Imported.Xhttp -> imported.value
            }
            val occurrence = occurrences.getOrDefault(profile.id, 0)
            occurrences[profile.id] = occurrence + 1
            if (occurrence == 0) {
                profile
            } else {
                profile.copy(
                    id = DesktopSubscriptionStore.localDuplicateProfileId(profile.id, occurrence),
                    localOccurrence = occurrence,
                )
            }
        }
    }

    private sealed interface Imported {
        data class Native(val value: DesktopImportedSingboxProfile) : Imported
        data class Xhttp(val value: DesktopSubscriptionProfile) : Imported
    }

    private data class Parsed(val profiles: List<Imported>, val skipped: Int)

    private fun parseInternal(text: String, groupId: String?): Parsed {
        validateInput(text, if (groupId == null) MAX_INPUT_BYTES else MAX_MANUAL_INPUT_BYTES)
        val (beans, rejectedModern) = parseBeans(text, manual = groupId != null)

        if (beans.any { it is ManualProfileBean }) {
            return parseManualProfile(beans)
        }

        validateSecureTls(beans)

        var skippedUnsupportedCount = rejectedModern
        val profiles = try {
            beans.asSequence()
                .mapNotNull { bean ->
                    val name = bean.displayName()
                        .filter { it >= ' ' && it.code != 0x7f }
                        .take(MAX_PROFILE_NAME_LENGTH)
                        .ifBlank { "${bean.serverAddress}:${bean.serverPort}" }
                    if (groupId != null && bean is VLESSBean && bean.type in setOf("xhttp", "splithttp")) {
                        val profile = try {
                            DesktopSubscriptionProfile.importedXhttp(groupId, name, bean)
                        } catch (_: IllegalArgumentException) {
                            skippedUnsupportedCount++
                            return@mapNotNull null
                        }
                        return@mapNotNull Imported.Xhttp(profile)
                    }
                    val canonical = ConfigBuilder.supportedCanonicalBean(bean) ?: run {
                        skippedUnsupportedCount++
                        return@mapNotNull null
                    }
                    val config = ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
                        selected = canonical,
                        wrappers = emptyList(),
                        socksPort = DESKTOP_SOCKS_PORT,
                        ipv6Enabled = false,
                    )
                    val profile = parseDesktopProfile(config)
                    Imported.Native(DesktopImportedSingboxProfile(name, profile))
                }
                .let { profiles ->
                    if (groupId != null) {
                        profiles.take(DesktopSubscriptionStore.MAX_LOCAL_PROFILES_PER_GROUP)
                    } else {
                        profiles.distinctBy {
                            when (it) {
                                is Imported.Native -> it.value.profile.sourceJson
                                is Imported.Xhttp -> it.value.id
                            }
                        }
                    }
                }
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
        return Parsed(profiles, skippedUnsupportedCount)
    }

    private fun validateSecureTls(beans: List<AbstractBean>) {
        if (beans.any { (it as? StandardV2RayBean)?.allowInsecure == true }) {
            throw DesktopSingboxShareImportException(
                ERROR_INSECURE_TLS,
                "Ссылка отключает проверку TLS-сертификата. Такой профиль не импортирован.",
            )
        }
    }

    private fun parseBeans(text: String, manual: Boolean): Pair<List<AbstractBean>, Int> {
        var rejectedModern = 0
        val beans = try {
            if (manual) {
                RawShareLinksParser.parse(text) { rejectedModern++ }.ifEmpty {
                    Base64BundleParser.parse(text) { rejectedModern++ }
                }
            } else {
                Base64BundleParser.parse(text) { rejectedModern++ }.ifEmpty {
                    RawShareLinksParser.parse(text) { rejectedModern++ }
                }
            }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("sing-box", "Parse sing-box share link", failure)
            throw DesktopSingboxShareImportException(ERROR_INVALID, "Не удалось разобрать текст профиля.")
        }
        if (beans.isEmpty()) {
            val code = if (manual && rejectedModern == 0) ERROR_INVALID else ERROR_UNSUPPORTED
            throw DesktopSingboxShareImportException(code, "Не найдены поддерживаемые серверы.")
        }
        if (!manual && beans.size > MAX_PROFILES) {
            throw DesktopSingboxShareImportException(
                ERROR_TOO_MANY,
                "За один раз можно импортировать не более $MAX_PROFILES серверов.",
            )
        }
        return beans to rejectedModern
    }

    private fun parseManualProfile(beans: List<AbstractBean>): Parsed {
        val imported = try {
            val bean = beans.single()
            val (label, json) = manualProfile(bean)
            val profile = SingboxDesktopProfile.parse(json)
            DesktopImportedSingboxProfile(label, profile)
        } catch (_: Exception) {
            throw DesktopSingboxShareImportException(ERROR_INVALID, "Проверьте параметры ручного профиля.")
        }
        return Parsed(listOf(Imported.Native(imported)), 0)
    }

    private fun validateInput(text: String, maxBytes: Int) {
        if (text.isBlank()) {
            throw DesktopSingboxShareImportException(ERROR_EMPTY, "Вставьте одну или несколько ссылок sing-box.")
        }
        if (text.length > maxBytes || text.toByteArray(Charsets.UTF_8).size > maxBytes) {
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

    const val MAX_MANUAL_INPUT_BYTES = 2 * 1024 * 1024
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
    val group = prepareDesktopManualSingboxGroup(groups, name, links)
    return (groups + group).also(store::save)
}

internal fun prepareDesktopManualSingboxGroup(
    groups: List<DesktopSubscriptionGroup>,
    name: String,
    links: String,
): DesktopSubscriptionGroup {
    val id = DesktopSubscriptionStore.newGroupId()
    val profiles = DesktopSingboxShareLinkImporter.parseManual(links, id)
    return DesktopSubscriptionGroup(
        id = id,
        name = name.trim().ifEmpty { "Ozero-${groups.size + 1}" },
        url = "",
        autoUpdate = false,
        userOrder = groups.size,
        serverCount = profiles.size,
        profiles = profiles,
    )
}
