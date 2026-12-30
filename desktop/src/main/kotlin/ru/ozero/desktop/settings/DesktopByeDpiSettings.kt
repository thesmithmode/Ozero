package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.app.ui.settings.engines.BYEDPI_UI_LABEL_KEYS
import ru.ozero.app.ui.settings.engines.ByeDpiDnsState
import ru.ozero.app.ui.settings.engines.ByeDpiScreenLabels
import ru.ozero.app.ui.settings.engines.SharedByeDpiSettingsScreen
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments
import ru.ozero.desktop.engines.singbox.SingboxDesktopConfigInspector
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.enginebyedpi.ByeDpiUiArgsBuilder
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

enum class DesktopByeDpiHostsMode { DISABLED, WHITELIST, BLACKLIST }

data class DesktopByeDpiSettings(
    val args: String = DEFAULT_ARGS,
    val hostsMode: DesktopByeDpiHostsMode = DesktopByeDpiHostsMode.DISABLED,
    val hosts: List<String> = emptyList(),
    val savedStrategies: List<DesktopSavedByeDpiStrategy> = emptyList(),
    val useUiMode: Boolean = false,
    val uiSettings: ByeDpiUiSettings = ByeDpiUiSettings.DEFAULT,
    val dnsServers: List<String> = emptyList(),
) {
    init {
        require(
            dnsServers.size <= RoutePlan.MAX_DNS_SERVERS &&
                dnsServers.all { SingboxDesktopConfigInspector.parseIpv4(it)?.joinToString(".") == it },
        ) { "Не удалось сохранить DNS-сервер." }
    }

    // The policy adapter accepts one primary IPv4. Auto inherits the selected desktop preset.
    internal fun policyDnsAddress(preferred: String): String = dnsServers.firstOrNull() ?: preferred

    fun effectiveArgs(): String {
        val command = if (useUiMode) {
            validateUiSettings(uiSettings)
            require(uiSettings.desyncMethod != ByeDpiUiSettings.DesyncMethod.FAKE || uiSettings.fakeOffset == 0) {
                "Параметр Fake Offset не поддерживается на ПК; установите 0."
            }
            val linux = System.getProperty("os.name").orEmpty().contains("linux", ignoreCase = true)
            require(linux || !uiSettings.tcpFastOpen) { "TCP Fast Open поддерживается только в Linux." }
            require(linux || !uiSettings.dropSack) { "Drop SACK поддерживается только в Linux." }
            ByeDpiUiArgsBuilder.buildArgsOnly(uiSettings).joinToString(" ")
        } else {
            args
        }
        val validated = ByeDpiDesktopArguments.parse(command)
            ?: throw IllegalArgumentException("Выбранные параметры ByeDPI не поддерживаются на этой платформе.")
        require(validated.joinToString(" ") == command.trim()) {
            "Параметры ByeDPI должны быть разделены пробелами без shell-кавычек."
        }
        return validated.joinToString(" ")
    }

    fun runtimeConfig(): String {
        val validatedArgs = effectiveArgs()
        val validatedHosts = validatedHosts()
        return JSONObject()
            .put("args", validatedArgs)
            .put("socksPort", 0)
            .put("hostsMode", hostsMode.name)
            .put("hosts", JSONArray(validatedHosts))
            .toString()
    }

    internal fun persistedJson(): JSONObject {
        runtimeConfig()
        return portableJson()
    }

    /** Validate saved data on either platform without authorizing it for execution. */
    internal fun portableJson(): JSONObject {
        val validatedHosts = validatedHosts()
        require(ByeDpiDesktopArguments.parseSavedCommand(args)?.joinToString(" ") == args.trim()) {
            "Сохранённая командная строка ByeDPI некорректна."
        }
        val hasUiState = useUiMode || uiSettings != ByeDpiUiSettings.DEFAULT
        if (hasUiState) validateUiSettings(uiSettings)
        val version = when {
            dnsServers.isNotEmpty() -> 4
            hasUiState -> 3
            savedStrategies.isNotEmpty() -> 2
            else -> 1
        }
        return JSONObject().put("version", version)
            .put("args", args).put("hostsMode", hostsMode.name)
            .put("hosts", JSONArray(validatedHosts))
            .apply {
                if (version >= 2) put("savedStrategies", DesktopSavedByeDpiStrategies.encode(savedStrategies))
                if (version >= 3) {
                    put("useUiMode", useUiMode)
                    put("uiSettings", JSONObject(uiSettings.toJson()))
                }
                if (version == 4) put("dnsServers", JSONArray(dnsServers))
            }
            .also {
                if (it.toString().toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) {
                    throw IOException("ByeDPI settings exceed size limit")
                }
            }
    }

    private fun validatedHosts(): List<String> = validateHosts(hosts).also {
        require(hostsMode != DesktopByeDpiHostsMode.WHITELIST || it.isNotEmpty()) {
            "Для списка разрешённых доменов укажите хотя бы один host."
        }
    }

    companion object {
        const val DEFAULT_ARGS = "-Kt,h -o1 -e97 -An -Ku -a1 -An"
        const val MAX_HOSTS = 256
        const val MAX_FILE_BYTES = 65_536L

        internal fun decodeDnsServers(json: JSONObject): List<String> {
            val servers = json.getJSONArray("dnsServers")
            require(servers.length() in 1..RoutePlan.MAX_DNS_SERVERS)
            return List(servers.length()) { servers.getString(it) }
        }

        internal fun validateUiSettings(settings: ByeDpiUiSettings) {
            require(
                settings.maxConnections >= 0 &&
                    settings.bufferSize >= 0 &&
                    settings.defaultTtl >= 0 &&
                    settings.fakeTtl >= 0 &&
                    settings.udpFakeCount >= 0,
            ) { "Параметры ByeDPI должны быть неотрицательными." }
            require(ByeDpiUiSettings.fromJson(settings.toJson()) == settings) {
                "Параметры интерфейса ByeDPI некорректны."
            }
            if (settings.desyncMethod == ByeDpiUiSettings.DesyncMethod.FAKE && settings.fakeSni.isNotEmpty()) {
                val sni = settings.fakeSni.trim()
                require('.' in sni && ByeDpiDesktopArguments.isDomain(sni)) {
                    "Укажите корректное доменное имя fake SNI."
                }
            }
        }

        fun validateHosts(hosts: List<String>): List<String> {
            require(hosts.size <= MAX_HOSTS) { "Слишком много записей hosts для ByeDPI." }
            val normalized = hosts.map { it.trim() }
            require(normalized.all(::isHostname)) { "Список hosts содержит некорректный домен." }
            return normalized.distinct()
        }

        private fun isHostname(host: String): Boolean =
            host.length in 1..253 &&
                !host.startsWith('.') &&
                !host.endsWith('.') &&
                host.split('.').all { label ->
                    label.length in 1..63 &&
                        !label.startsWith('-') &&
                        !label.endsWith('-') &&
                        label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
                }
    }
}

internal class DesktopByeDpiSettingsStore(
    file: Path = DesktopPaths.current.byeDpi(),
) {
    private val settingsFile = file.toAbsolutePath().normalize()
    private val directory = settingsFile.parent ?: throw IllegalArgumentException("Settings file needs a parent")

    fun load(): DesktopByeDpiSettings {
        validatePath()
        if (!Files.exists(settingsFile, LinkOption.NOFOLLOW_LINKS)) {
            return DesktopByeDpiSettings(useUiMode = true)
        }
        if (Files.size(settingsFile) >
            DesktopByeDpiSettings.MAX_FILE_BYTES
        ) {
            throw IOException("ByeDPI settings exceed size limit")
        }
        return try {
            val root = JSONObject(Files.readString(settingsFile, Charsets.UTF_8))
            val fields = setOf("version", "args", "hostsMode", "hosts")
            val version = root.get("version") as? Int ?: throw IllegalArgumentException()
            require(version in 1..4)
            val expected = fields + (if (version == 1) emptySet() else setOf("savedStrategies")) +
                (if (version >= 3) setOf("useUiMode", "uiSettings") else emptySet()) +
                (if (version == 4) setOf("dnsServers") else emptySet())
            require(root.keys().asSequence().toSet() == expected)
            val args = root.opt("args") as? String ?: throw IllegalArgumentException()
            val mode = DesktopByeDpiHostsMode.valueOf(root.optString("hostsMode"))
            val array = root.optJSONArray("hosts") ?: throw IllegalArgumentException()
            val hosts = (0 until array.length()).map { array.get(it) as? String ?: throw IllegalArgumentException() }
            require(mode != DesktopByeDpiHostsMode.WHITELIST || hosts.isNotEmpty())
            val saved = if (version == 1) {
                emptyList()
            } else {
                DesktopSavedByeDpiStrategies.decode(root.getJSONArray("savedStrategies"))
            }
            val ui = if (version >= 3) root.getJSONObject("uiSettings") else null
            val uiSettings = ui?.let { ByeDpiUiSettings.fromJson(it.toString()) } ?: ByeDpiUiSettings.DEFAULT
            require(ui == null || ui.similar(JSONObject(uiSettings.toJson())))
            val useUiMode = if (version >= 3) {
                root.get("useUiMode") as? Boolean ?: throw IllegalArgumentException()
            } else {
                false
            }
            val dns = if (version == 4) DesktopByeDpiSettings.decodeDnsServers(root) else emptyList()
            DesktopByeDpiSettings(
                args, mode, DesktopByeDpiSettings.validateHosts(hosts), saved, useUiMode, uiSettings, dns,
            )
                .also { loaded ->
                    if (version < 3) {
                        loaded.runtimeConfig()
                    } else {
                        DesktopByeDpiSettings.validateUiSettings(uiSettings)
                        require(ByeDpiDesktopArguments.parseSavedCommand(args)?.joinToString(" ") == args.trim())
                    }
                }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("ByeDPI", "Read ByeDPI settings", failure)
            throw IOException("ByeDPI settings file is invalid")
        }
    }

    fun save(settings: DesktopByeDpiSettings) {
        val contents = settings.persistedJson().toString().toByteArray(Charsets.UTF_8)
        try {
            restore(contents)
        } finally {
            contents.fill(0)
        }
    }

    internal fun snapshot(): ByteArray? = synchronized(LOCK) {
        DesktopPrivateFiles.snapshot(settingsFile, DesktopByeDpiSettings.MAX_FILE_BYTES.toInt(), "ByeDPI settings file")
    }

    internal fun restore(contents: ByteArray?) {
        synchronized(LOCK) {
            if (contents == null) {
                validatePath()
                Files.deleteIfExists(settingsFile)
                return
            }
            if (contents.size > DesktopByeDpiSettings.MAX_FILE_BYTES) {
                throw IOException("ByeDPI settings exceed size limit")
            }
            Files.createDirectories(directory)
            DesktopPrivateFiles.restrictDirectory(directory)
            validatePath()
            val temporary = DesktopPrivateFiles.temporary(directory, ".ozero-bydpi-", ".tmp")
            try {
                FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                    val buffer = ByteBuffer.wrap(contents)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
                try {
                    Files.move(
                        temporary,
                        settingsFile,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (failure: AtomicMoveNotSupportedException) {
                    throw IOException("Filesystem does not support atomic ByeDPI settings replacement", failure)
                }
                DesktopPrivateFiles.restrictFile(settingsFile)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    private fun validatePath() {
        if (Files.exists(settingsFile, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(settingsFile, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("ByeDPI settings path is not a regular file")
        }
    }

    private companion object {
        val LOCK = Any()
    }
}

@Composable
internal fun desktopByeDpiUiLabels(settings: ByeDpiUiSettings): Map<String, String> =
    BYEDPI_UI_LABEL_KEYS.associateWith { key ->
        if (key == "byedpi_ui_current_method_fmt") {
            desktopString(key, settings.desyncMethod.name)
        } else {
            desktopString(key)
        }
    }

@Composable
fun DesktopByeDpiSettingsEditor(
    settings: DesktopByeDpiSettings,
    error: String?,
    enabled: Boolean,
    onSave: (DesktopByeDpiSettings) -> Unit,
    modifier: Modifier = Modifier,
    onStrategy: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
) {
    var args by remember(settings) { mutableStateOf(settings.args) }
    var commandLineMode by remember(settings.useUiMode) { mutableStateOf(!settings.useUiMode) }
    var uiSettings by remember(settings) { mutableStateOf(settings.uiSettings) }
    val savedDns = settings.dnsServers.joinToString(", ")
    var dnsText by remember(savedDns) { mutableStateOf(savedDns) }
    val usingDefault = settings.args == DesktopByeDpiSettings.DEFAULT_ARGS
    val argsChanged = args != settings.args
    val modeChanged = commandLineMode == settings.useUiMode
    val uiChanged = uiSettings != settings.uiSettings
    val dirty = argsChanged || modeChanged || uiChanged || dnsText != savedDns
    var validationError by remember(settings) { mutableStateOf<String?>(null) }
    SharedByeDpiSettingsScreen(
        labels = desktopByeDpiScreenLabels(),
        uiLabels = desktopByeDpiUiLabels(uiSettings),
        useUiMode = !commandLineMode, uiSettings = uiSettings, args = args,
        enabled = enabled, saveEnabled = enabled && (dirty || error != null),
        resetEnabled = enabled && !usingDefault,
        onModeChange = {
            commandLineMode = !it
            validationError = null
        },
        onUiChange = {
            uiSettings = it
            validationError = null
        },
        onArgsChange = {
            args = it
            validationError = null
        },
        onSave = {
            runCatching {
                desktopByeDpiCandidate(settings, args, commandLineMode, uiSettings, dnsText)
            }.onSuccess {
                validationError = null
                args = it.args
                dnsText = it.dnsServers.joinToString(", ")
                onSave(it)
            }
                .onFailure { validationError = it.message ?: "Параметры ByeDPI некорректны." }
        },
        onReset = {
            validationError = null
            onSave(settings.copy(args = DesktopByeDpiSettings.DEFAULT_ARGS, uiSettings = ByeDpiUiSettings.DEFAULT))
        },
        onBack = onBack, onStrategy = onStrategy, modifier = modifier,
        error = validationError ?: error,
        commandStatus = desktopByeDpiCommandStatus(usingDefault),
        dns = ByeDpiDnsState(
            text = dnsText,
            title = desktopString("byedpi_dns_label"),
            description = desktopString("byedpi_dns_description"),
            automatic = desktopString("byedpi_dns_auto"),
            fieldLabel = desktopString("byedpi_dns_field_label"),
            onPreset = {
                dnsText = it.joinToString(", ")
                validationError = null
            },
            onChange = {
                dnsText = it
                validationError = null
            },
        ),
    )
}

@Composable
private fun desktopByeDpiScreenLabels(): ByeDpiScreenLabels =
    ByeDpiScreenLabels(
        modeTitle = desktopString("byedpi_mode_title"),
        simple = desktopString("byedpi_mode_segment_ui"),
        command = desktopString("byedpi_mode_segment_cmd"),
        uiHint = desktopString("byedpi_mode_ui_hint"),
        commandHint = desktopString("byedpi_mode_cmd_hint"),
        argsDescription = desktopString("byedpi_args_description"),
        save = desktopString("byedpi_save"), reset = desktopString("byedpi_reset"),
        strategy = desktopString("strategy_test_open"),
        strategySummary = desktopString("strategy_test_summary"),
    )

@Composable
private fun desktopByeDpiCommandStatus(usingDefault: Boolean): String =
    if (usingDefault) {
        desktopString("byedpi_using_default_fmt", DesktopByeDpiSettings.DEFAULT_ARGS)
    } else {
        desktopString("byedpi_using_override")
    }

private fun desktopByeDpiCandidate(
    settings: DesktopByeDpiSettings,
    args: String,
    commandLineMode: Boolean,
    uiSettings: ByeDpiUiSettings,
    dnsText: String,
): DesktopByeDpiSettings {
    val candidate = settings.copy(
        args = args.trim().ifBlank { DesktopByeDpiSettings.DEFAULT_ARGS },
        useUiMode = !commandLineMode,
        uiSettings = uiSettings,
        dnsServers = dnsText.split(',').map(String::trim).filter(String::isNotEmpty),
    )
    candidate.persistedJson()
    return candidate
}
