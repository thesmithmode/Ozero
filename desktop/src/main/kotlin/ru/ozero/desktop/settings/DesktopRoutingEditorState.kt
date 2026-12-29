package ru.ozero.desktop.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.desktop.vpn.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupOps
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingPresets

/**
 * Holds the v3 routing config shown by the «Маршрутизация» screen and persists every accepted change.
 * A change that the store or the platform rejects leaves the previous config in place with an error.
 */
internal class DesktopRoutingEditorState(
    private val store: DesktopRoutingPolicyStore,
    osName: String = System.getProperty("os.name").orEmpty(),
) {
    /** Windows keeps the kill switch on, so a direct route cannot exist there. */
    val directAllowed: Boolean = !osName.startsWith("Windows", ignoreCase = true)
    val linux: Boolean = osName.startsWith("Linux", ignoreCase = true)
    private val defaultConfig = DesktopRoutingPolicyStore.defaultConfig(osName)

    var config: RoutingConfig by mutableStateOf(defaultConfig)
        private set
    private var actionError: String? by mutableStateOf(null)
    private var blockingError: String? by mutableStateOf(null)
    val error: String? get() = actionError ?: blockingError

    /** False while the stored file is unreadable; connecting is refused until a valid config is saved. */
    var valid: Boolean by mutableStateOf(true)
        private set
    var saving: Boolean by mutableStateOf(false)
        private set

    init {
        runCatching { store.loadConfig(osName) }
            .onSuccess { config = it }
            .onFailure {
                valid = false
                blockingError = LOAD_FAILED
            }
    }

    fun setEnabled(id: String, enabled: Boolean): Boolean {
        if (enabled && config.groups.firstOrNull { it.id == id }?.sources?.isEmpty() == true) {
            actionError = EMPTY_GROUP_MESSAGE
            return false
        }
        return commit { RoutingGroupOps.setEnabled(config, id, enabled) }
    }

    fun move(id: String, delta: Int): Boolean = commit { RoutingGroupOps.move(config, id, delta) }

    fun remove(id: String): Boolean = commit { RoutingGroupOps.remove(config, id) }

    /** Adds a disabled «Новая группа» (no placeholder rule, N-21) and returns it for editing. */
    fun add(): RoutingGroup? {
        var added: RoutingGroup? = null
        val saved = commit(keepDraftOnFailure = false) {
            RoutingGroupOps.addGroup(config).also { added = it.second }.first
        }
        return added.takeIf { saved }
    }

    val canAddGroup: Boolean get() = config.groups.size < RoutingModelRules.MAX_GROUPS

    fun newDraft(): DesktopRoutingGroupDraft? =
        if (canAddGroup) DesktopRoutingGroupDraft(RoutingGroupOps.addGroup(config).second) else null

    fun insert(group: RoutingGroup): Boolean = commit(keepDraftOnFailure = false) {
        require(config.groups.none { it.id == group.id })
        DesktopRoutingConfigJson.validateGroup(group)
        config.copy(groups = config.groups + group)
    }

    fun update(group: RoutingGroup): Boolean = commit(keepDraftOnFailure = false) {
        DesktopRoutingConfigJson.validateGroup(group)
        RoutingGroupOps.update(config, group)
    }

    fun setFinal(action: RoutingGroupAction): Boolean = commit { config.copy(finalAction = action) }

    // The Windows recovery button must remain visible for retry if persistence fails.
    fun setPrivateDirect(enabled: Boolean): Boolean = commit(keepDraftOnFailure = directAllowed) {
        config.copy(privateDirect = enabled)
    }

    fun setDnsProvider(provider: DnsProvider): Boolean = commit { config.copy(dnsProvider = provider) }

    fun applyRussiaPreset(): Boolean = commit(keepDraftOnFailure = false) {
        RoutingPresets.russia().copy(dnsProvider = config.dnsProvider)
    }

    fun applyFullTunnelPreset(): Boolean = commit(keepDraftOnFailure = false) {
        RoutingPresets.fullTunnel().copy(dnsProvider = config.dnsProvider)
    }

    fun showMessage(message: String?) {
        actionError = message
    }

    /** Replaces the config with v1/v2/v3 JSON; invalid input leaves the stored file untouched. */
    fun importJson(json: String): Boolean = commit { DesktopRoutingConfigJson.fromJson(json) }

    fun prepareImport(json: String): RoutingConfig =
        DesktopRoutingConfigJson.fromJson(json).also(this::checkPlatform)

    fun applyImport(next: RoutingConfig): Boolean = commit { next }

    fun exportJson(): String = DesktopRoutingConfigJson.toJson(config)

    /**
     * Rejected changes (invalid group, direct route on Windows) never reach memory. An accepted change
     * that cannot be written stays on screen and blocks connecting until a later save succeeds, so the
     * runtime never starts with rules other than the ones shown.
     */
    private fun commit(keepDraftOnFailure: Boolean = true, change: () -> RoutingConfig): Boolean {
        val next = runCatching { change().also(this::checkPlatform) }.getOrElse {
            actionError = routingFailureMessage(it, INVALID_CHANGE)
            return false
        }
        saving = true
        val saveResult = try {
            runCatching { store.saveConfig(next) }
        } finally {
            saving = false
        }
        return saveResult.fold(
            onSuccess = {
                config = next
                valid = true
                actionError = null
                blockingError = null
                true
            },
            onFailure = {
                // A group form already keeps its own draft. Advancing its original here would make retry stale.
                if (keepDraftOnFailure) config = next
                valid = false
                actionError = null
                blockingError = routingFailureMessage(it, SAVE_FAILED)
                false
            },
        )
    }

    internal fun displayRestoredConfig(next: RoutingConfig) {
        config = next
        valid = true
        actionError = null
        blockingError = null
    }

    companion object {
        const val LOAD_FAILED = "Не удалось загрузить правила маршрутизации."
        const val SAVE_FAILED = "Не удалось сохранить правила маршрутизации."
        const val INVALID_CHANGE = "Изменение правил маршрутизации отклонено."
        const val EMPTY_GROUP_MESSAGE =
            "Добавьте в группу хотя бы один список, домен, адрес или процесс, чтобы включить её."
        const val DIRECT_UNAVAILABLE_MESSAGE =
            "На Windows прямой маршрут недоступен: kill switch пропускает трафик только через VPN."
    }
}

internal fun routingFailureMessage(failure: Throwable, fallback: String): String =
    when (failure.message) {
        RoutingConfigSingboxCompiler.DIRECT_UNAVAILABLE -> DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE
        "Routing policy JSON is invalid" -> "Некорректный JSON. Проверьте синтаксис и повторите импорт."
        "Routing policy version is unsupported" -> "Версия JSON не поддерживается."
        "Routing policy JSON exceeds the size limit" -> "JSON превышает допустимый размер."
        "Domains must be canonical" -> "Домены должны быть в каноническом формате."
        "Domain suffixes must be canonical" -> "Проверьте суффиксы доменов."
        "Domain selector is invalid", "Domain selector must not be an IP address" -> "Проверьте доменное имя."
        "IP networks must be canonical CIDR prefixes" -> "Проверьте IP-адреса и подсети."
        "Domain keywords must not contain whitespace" -> "Ключевые слова не должны содержать пробелы."
        "Domain regex is invalid" -> "Проверьте регулярное выражение домена."
        "Process names must be file names" -> "Укажите имя файла процесса."
        "Process paths must be absolute" -> "Укажите абсолютный путь к процессу."
        else -> fallback
    }

internal fun routingFeedbackText(message: String, languageTag: String): String = when (message) {
    DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE -> DesktopStrings.get("routing_direct_unavailable", languageTag)
    DesktopRoutingEditorState.SAVE_FAILED -> DesktopStrings.get("routing_region_save_failed", languageTag)
    "JSON превышает допустимый размер." -> ru.ozero.shared.routing.routingEditorText("json_size", languageTag)
    else -> {
        val key = routingFeedbackKey(message)
        if (key == null) message else DesktopStrings.get("routing_feedback_$key", languageTag)
    }
}

private fun routingFeedbackKey(message: String): String? = when (message) {
            DesktopRoutingEditorState.LOAD_FAILED -> "load"
            DesktopRoutingEditorState.INVALID_CHANGE -> "change"
            DesktopRoutingEditorState.EMPTY_GROUP_MESSAGE -> "empty"
            "Некорректный JSON. Проверьте синтаксис и повторите импорт." -> "json"
            "Версия JSON не поддерживается." -> "version"
            "Домены должны быть в каноническом формате." -> "domains"
            "Проверьте суффиксы доменов." -> "suffix"
            "Проверьте доменное имя." -> "domain"
            "Проверьте IP-адреса и подсети." -> "cidr"
            "Ключевые слова не должны содержать пробелы." -> "keyword"
            "Проверьте регулярное выражение домена." -> "regex"
            "Укажите имя файла процесса." -> "process"
            "Укажите абсолютный путь к процессу." -> "path"
            else -> null
}

internal fun DesktopRoutingEditorState.checkPlatform(next: RoutingConfig) {
    if (directAllowed) return
    val direct = next.finalAction.kind == RoutingGroupActionKind.DIRECT ||
        next.enabledGroups.any { it.action.kind == RoutingGroupActionKind.DIRECT }
    require(!direct) { RoutingConfigSingboxCompiler.DIRECT_UNAVAILABLE }
}
