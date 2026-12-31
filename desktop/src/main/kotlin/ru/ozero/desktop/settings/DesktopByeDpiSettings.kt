package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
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
import ru.ozero.enginebyedpi.ByeDpiUiArgsBuilder
import ru.ozero.enginescore.ByeDpiSavedStrategy
import ru.ozero.enginescore.DesktopByeDpiPortableSettings
import ru.ozero.enginescore.DesktopByeDpiSection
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
        DesktopByeDpiSection.validateDnsServers(dnsServers)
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
    internal fun portableJson(): JSONObject = DesktopByeDpiSection.portableJson(
        DesktopByeDpiPortableSettings(
            args, hostsMode.name, hosts,
            savedStrategies.map { ByeDpiSavedStrategy(it.id, it.name, it.args, it.pinned, it.addedAtMillis) },
            useUiMode, uiSettings, dnsServers,
        ),
    )

    private fun validatedHosts(): List<String> = validateHosts(hosts).also {
        require(hostsMode != DesktopByeDpiHostsMode.WHITELIST || it.isNotEmpty()) {
            "Для списка разрешённых доменов укажите хотя бы один host."
        }
    }

    companion object {
        const val DEFAULT_ARGS = "-Kt,h -o1 -e97 -An -Ku -a1 -An"
        const val MAX_HOSTS = DesktopByeDpiSection.MAX_HOSTS
        const val MAX_FILE_BYTES = DesktopByeDpiSection.MAX_FILE_BYTES

        internal fun decodeDnsServers(json: JSONObject): List<String> = DesktopByeDpiSection.decodeDnsServers(json)

        internal fun validateUiSettings(settings: ByeDpiUiSettings) = DesktopByeDpiSection.validateUiSettings(settings)

        fun validateHosts(hosts: List<String>): List<String> = DesktopByeDpiSection.validateHosts(hosts)
    }
}

internal class DesktopByeDpiSettingsStore(
    file: Path = DesktopPaths.current.byeDpi(),
    private val secureReplacement: (Path) -> Unit = DesktopPrivateFiles::restrictFile,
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
            val version = root.get("version") as? Int ?: throw IllegalArgumentException()
            val decoded = DesktopByeDpiSection.decodeStored(root, version)
            decoded.copy(hosts = DesktopByeDpiSettings.validateHosts(decoded.hosts)).toDesktop().also { loaded ->
                if (version < 3) loaded.runtimeConfig() else DesktopByeDpiSettings.validateUiSettings(loaded.uiSettings)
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
                secureReplacement(temporary)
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
    val dirty =
        args != settings.args ||
            commandLineMode == settings.useUiMode ||
            uiSettings != settings.uiSettings ||
            dnsText != savedDns
    var validationError by remember(settings) { mutableStateOf<String?>(null) }
    var pendingSave by rememberPendingSave(settings, error) { candidate ->
        args = candidate.args
        dnsText = candidate.dnsServers.joinToString(", ")
    }
    SharedByeDpiSettingsScreen(
        labels = desktopByeDpiScreenLabels(),
        uiLabels = desktopByeDpiUiLabels(uiSettings),
        useUiMode = !commandLineMode, uiSettings = uiSettings, args = args,
        enabled = enabled, saveEnabled = enabled && (dirty || error != null),
        resetEnabled = enabled && !usingDefault,
        onModeChange = {
            pendingSave = null
            commandLineMode = !it
            validationError = null
        },
        onUiChange = {
            pendingSave = null
            uiSettings = it
            validationError = null
        },
        onArgsChange = {
            pendingSave = null
            args = it
            validationError = null
        },
        onSave = {
            runCatching {
                desktopByeDpiCandidate(settings, args, commandLineMode, uiSettings, dnsText)
            }.onSuccess {
                validationError = null
                pendingSave = it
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
        dns = desktopByeDpiDnsState(
            text = dnsText,
            onPreset = {
                pendingSave = null
                dnsText = it.joinToString(", ")
                validationError = null
            },
            onChange = {
                pendingSave = null
                dnsText = it
                validationError = null
            },
        ),
    )
}

@Composable
private fun desktopByeDpiDnsState(
    text: String,
    onPreset: (List<String>) -> Unit,
    onChange: (String) -> Unit,
): ByeDpiDnsState = ByeDpiDnsState(
    text = text,
    title = desktopString("byedpi_dns_label"),
    description = desktopString("byedpi_dns_description"),
    automatic = desktopString("byedpi_dns_auto"),
    fieldLabel = desktopString("byedpi_dns_field_label"),
    onPreset = onPreset,
    onChange = onChange,
)

@Composable
private fun rememberPendingSave(
    settings: DesktopByeDpiSettings,
    error: String?,
    onConfirmed: (DesktopByeDpiSettings) -> Unit,
): MutableState<DesktopByeDpiSettings?> {
    val pending = remember { mutableStateOf<DesktopByeDpiSettings?>(null) }
    val candidate = pending.value
    SideEffect {
        candidate?.let {
            if (error == null && settings == candidate) {
                onConfirmed(candidate)
                pending.value = null
            } else if (error != null) {
                pending.value = null
            }
        }
    }
    return pending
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
