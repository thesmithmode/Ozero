package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.app.ui.settings.engines.BYEDPI_UI_LABEL_KEYS
import ru.ozero.app.ui.settings.engines.ByeDpiModeSelector
import ru.ozero.app.ui.settings.engines.SharedByeDpiUiModeSection
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments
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
) {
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
            hasUiState -> 3
            savedStrategies.isNotEmpty() -> 2
            else -> 1
        }
        return JSONObject().put("version", version)
            .put("args", args).put("hostsMode", hostsMode.name)
            .put("hosts", JSONArray(validatedHosts))
            .apply {
                if (version >= 2) put("savedStrategies", DesktopSavedByeDpiStrategies.encode(savedStrategies))
                if (version == 3) {
                    put("useUiMode", useUiMode)
                    put("uiSettings", JSONObject(uiSettings.toJson()))
                }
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
            require(version == 1 || version == 2 || version == 3)
            val expected = fields + (if (version == 1) emptySet() else setOf("savedStrategies")) +
                (if (version == 3) setOf("useUiMode", "uiSettings") else emptySet())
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
            val ui = if (version == 3) root.getJSONObject("uiSettings") else null
            val uiSettings = ui?.let { ByeDpiUiSettings.fromJson(it.toString()) } ?: ByeDpiUiSettings.DEFAULT
            require(ui == null || ui.similar(JSONObject(uiSettings.toJson())))
            val useUiMode = if (version == 3) {
                root.get("useUiMode") as? Boolean ?: throw IllegalArgumentException()
            } else {
                false
            }
            DesktopByeDpiSettings(args, mode, DesktopByeDpiSettings.validateHosts(hosts), saved, useUiMode, uiSettings)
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
) {
    var args by remember(settings) { mutableStateOf(settings.args) }
    var hostsText by remember(settings) { mutableStateOf(settings.hosts.joinToString("\n")) }
    var mode by remember(settings) { mutableStateOf(settings.hostsMode) }
    var commandLineMode by remember(settings) { mutableStateOf(!settings.useUiMode) }
    var uiSettings by remember(settings) { mutableStateOf(settings.uiSettings) }
    val filterChanged = mode != settings.hostsMode || hostsText != settings.hosts.joinToString("\n")
    val argsChanged = args.trim() != settings.args
    val modeChanged = commandLineMode == settings.useUiMode
    val uiChanged = uiSettings != settings.uiSettings
    val dirty = filterChanged || argsChanged || modeChanged || uiChanged
    var validationError by remember(settings) { mutableStateOf<String?>(null) }
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ByeDpiModeSelector(
            title = desktopString("byedpi_mode_title"),
            simple = desktopString("byedpi_mode_segment_ui"),
            command = desktopString("byedpi_mode_segment_cmd"),
            useUiMode = !commandLineMode,
            onChange = {
                commandLineMode = !it
                validationError = null
            },
            enabled = enabled,
        )
        if (commandLineMode) {
            Text(
                desktopString("byedpi_mode_cmd_hint"),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(desktopString("byedpi_args_description"), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                args,
                {
                    args = it
                    validationError = null
                },
                Modifier.fillMaxWidth().testTag("byedpi_args_field"),
                label = { Text("ByeDPI args") },
                enabled = enabled,
                minLines = 2,
            )
        } else {
            Text(desktopString("byedpi_mode_ui_hint"), style = MaterialTheme.typography.bodySmall)
            SharedByeDpiUiModeSection(
                settings = uiSettings,
                labels = desktopByeDpiUiLabels(uiSettings),
                enabled = enabled,
                onChange = {
                    uiSettings = it
                    validationError = null
                },
            )
        }
        HorizontalDivider()
        Text("Фильтр hosts", style = MaterialTheme.typography.titleSmall)
        HostsModeSelector(mode, enabled) {
            mode = it
            validationError = null
        }
        OutlinedTextField(
            hostsText,
            {
                hostsText = it
                validationError = null
            },
            Modifier.fillMaxWidth(),
            label = { Text("Домены, по одному на строку") },
            enabled = enabled, minLines = 3,
        )
        (validationError ?: error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (dirty) {
            Text("Есть несохранённые изменения", style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                modifier = Modifier.testTag("byedpi_reset_btn"),
                enabled = enabled && dirty,
                onClick = {
                    args = settings.args
                    hostsText = settings.hosts.joinToString("\n")
                    mode = settings.hostsMode
                    commandLineMode = !settings.useUiMode
                    uiSettings = settings.uiSettings
                    validationError = null
                },
            ) { Text("Сброс") }
            Button(
                modifier = Modifier.weight(1f).testTag("byedpi_save_btn"),
                onClick = {
                    runCatching {
                        val candidate = settings.copy(
                            args = args.trim(),
                            useUiMode = !commandLineMode,
                            uiSettings = uiSettings,
                            hostsMode = mode,
                            hosts = hostsText.lineSequence().map(String::trim).filter(String::isNotEmpty).toList(),
                        )
                        candidate.persistedJson()
                        candidate
                    }.onSuccess {
                        validationError = null
                        onSave(it)
                    }.onFailure { validationError = it.message ?: "Параметры ByeDPI некорректны." }
                },
                enabled = enabled && (filterChanged || modeChanged || uiChanged || argsChanged || error != null),
            ) {
                Text("Сохранить параметры")
            }
        }
    }
}

@Composable
private fun HostsModeSelector(
    mode: DesktopByeDpiHostsMode,
    enabled: Boolean,
    onChange: (DesktopByeDpiHostsMode) -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        DesktopByeDpiHostsMode.entries.forEach { option ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = mode == option,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onChange(option) },
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = mode == option, onClick = null, enabled = enabled)
                Text(
                    when (option) {
                        DesktopByeDpiHostsMode.DISABLED -> "Выключен"
                        DesktopByeDpiHostsMode.WHITELIST -> "Только указанные домены"
                        DesktopByeDpiHostsMode.BLACKLIST -> "Исключить указанные домены"
                    },
                    modifier = Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}
