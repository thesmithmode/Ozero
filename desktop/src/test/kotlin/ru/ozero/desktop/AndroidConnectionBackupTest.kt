package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupMasque
import ru.ozero.corebackup.BackupSavedStrategy
import ru.ozero.corebackup.BackupStrategy
import ru.ozero.corebackup.BackupSettings
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.corebackup.BackupUrnetwork
import ru.ozero.corebackup.BackupWarpSlot
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.enginebyedpi.ByeDpiUiArgsBuilder
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.VLESSBean
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import javax.swing.SwingUtilities

private val androidBackupSettings = BackupSettings(
    splitMode = null,
    ipv6Enabled = true,
    autoStart = true,
    manualEngine = "WARP",
    bydpiWinningArgs = null,
    urnetworkEnabled = true,
    urnetworkJwt = "synthetic-device-credential",
    customDnsServers = null,
    hostsMode = "BLACKLIST",
    hostsList = "fixture.example",
    uiLocaleTag = "fr",
    appMode = null,
    fptnToken = "fptn:" + Base64.getEncoder().encodeToString(
        """
        {"version":1,"username":"fixture","password":"synthetic-password","servers":[
          {"name":"Fixture","host":"fptn.example","port":443}
        ]}
        """.trimIndent().toByteArray(),
    ),
    operaRegion = "AS",
    operaSelection = "first",
    operaServerAddress = "node.example,192.0.2.7:443",
    bydpiUseUiMode = true,
    bydpiUiSettingsJson = ByeDpiUiSettings.DEFAULT.toJson(),
    gfVpnOptions = "synthetic-android-sdk-options",
)

private fun androidRow(id: Int): JSONObject =
    JSONObject().put("id", id).put("name", "Profile $id").put(
        "profile",
        PortableProfileJson.encode(
            VLESSBean().apply {
                serverAddress = "node-$id.example"
                serverPort = 443
                uuid = UUID(0, id.toLong()).toString()
                encryption = "none"
                security = "tls"
                allowInsecure = true // Consent belongs to the original device, not its backup.
            },
        ),
    )

private fun androidGroup(name: String, url: String, ids: IntRange, connected: Boolean): JSONObject =
    JSONObject().put("name", name).put("url", url).put("builtIn", false).put("autoUpdate", true)
        .put("delay", 60).put("whenConnected", connected).put("profiles", JSONArray(ids.map(::androidRow)))

private fun portableAndroidBackup(
    selection: Long = 60,
    chain: List<Long> = listOf(59, 61),
    transform: (AppBackupData) -> AppBackupData = { it },
): ByteArray =
    AppBackupSerializer.serializeEncrypted(
        AppBackupData(
            exportedAt = "2026-12-24T00:00:00Z",
            settings = androidBackupSettings,
            urnetwork = BackupUrnetwork(deviceSeed = "synthetic-device-seed"),
            warpSlots = listOf(
                BackupWarpSlot(
                    id = "27cfc399-6190-4d17-8a74-89044d633386",
                    name = "Android WARP",
                    isActive = true,
                    privateKey = Base64.getEncoder().encodeToString(ByteArray(32) { 4 }),
                    publicKey = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=",
                    peerPublicKey = "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=",
                    peerEndpoint = "198.51.100.11:2408",
                    interfaceAddressV4 = "10.64.0.2/32",
                    interfaceAddressV6 = "fd00::2/128",
                    accountLicense = "",
                    mtu = 1280,
                    dnsServers = listOf("1.1.1.1"),
                    keepaliveSeconds = 25,
                    awgJc = 5,
                    awgJmin = 100,
                    awgJmax = 200,
                    awgS1 = 0,
                    awgS2 = 0,
                    awgH1 = 1,
                    awgH2 = 2,
                    awgH3 = 3,
                    awgH4 = 4,
                ),
            ),
            splitRules = emptyList(),
            strategy = BackupStrategy(
                savedStrategies = listOf(
                    BackupSavedStrategy("fixture-1", "-Kt -s1 -An", "Saved fixture", true),
                    BackupSavedStrategy("fixture-2", "--ip 0.0.0.0 -p 1234", "Unsupported", false),
                ),
            ),
            masque = BackupMasque(
                profileJson = """
                    {"private_key":"fixture","endpoint_pub_key":"fixture","endpoint_v4":"192.0.2.3",
                     "ipv4":"10.0.0.1","ipv6":"fd00::1","id":"fixture","access_token":"fixture"}
                """.trimIndent(),
                transport = "H2",
                autoEnabled = true,
            ),
            singbox = BackupSingbox(
                JSONObject().put(
                    "groups",
                    JSONArray(
                        listOf(
                            androidGroup("Remote", "https://subscription.example/profile", 1..60, true),
                            androidGroup("Local", "", 61..62, false),
                        ),
                    ),
                ).put("chain", JSONArray(chain)).put("selected", selection).toString(),
            ),
        ).let(transform),
    )

internal class AndroidConnectionBackupTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `preview keeps the authenticated Android archive and applies only confirmed sections`() {
        val input = directory.resolve("pending.ozb")
        Files.write(input, portableAndroidBackup())
        val document = AndroidConnectionBackup.open(input)
        assertEquals(BackupCategory.standard, document.availableCategories())
        Files.write(input, byteArrayOf(1, 2, 3))
        val current = DesktopBackupData(DesktopUserPreferences(languageTag = "en"), emptyList())
        val selected = setOf(BackupCategory.MASQUE)
        val restored = document.restore(current, selected).data
        assertEquals(selected, restored.categories)
        assertEquals(current.preferences, restored.preferences)
        assertEquals(current.warpProfiles, restored.warpProfiles)
        assertEquals(current.byeDpiSettings, restored.byeDpiSettings)
        assertEquals("H2", restored.masqueTransport)
    }

    @Test
    fun `genuine Android archive retains chosen profiles and chain within desktop cap`() {
        val input = directory.resolve("android.ozb")
        Files.write(input, portableAndroidBackup())
        assertTrue(AndroidConnectionBackup.isAndroidArchive(input))
        val original = DesktopUserPreferences(languageTag = "en", autoConnect = false)
        val transfer = AndroidConnectionBackup.read(
            input, DesktopBackupData(original, emptyList()), BackupCategory.standard,
        )
        val data = transfer.data
        assertEquals(BackupCategory.standard, data.categories)
        assertEquals(1, transfer.byeDpiSkipped)
        assertEquals(1, transfer.warpProfilesWithDefaultRoutes)
        val expectedByeDpiArgs = ByeDpiUiArgsBuilder.buildArgsOnly(ByeDpiUiSettings.DEFAULT).joinToString(" ")
        assertTrue(data.byeDpiSettings.useUiMode)
        assertEquals(expectedByeDpiArgs, data.byeDpiSettings.effectiveArgs())
        assertEquals(DesktopByeDpiSettings.DEFAULT_ARGS, data.byeDpiSettings.args)
        assertEquals(listOf("fixture.example"), data.byeDpiSettings.hosts)
        assertTrue(data.byeDpiSettings.savedStrategies.single().pinned)
        assertEquals(10, transfer.omittedProfiles)
        assertTrue(transfer.pausedConnectedOnlyRefresh)
        val (remote, local) = data.subscriptionGroups
        assertEquals(60, remote.serverCount)
        assertEquals(50, remote.profiles.size)
        assertFalse(remote.autoUpdate)
        assertTrue(local.local)
        assertFalse(local.autoUpdate)
        assertEquals(2, local.profiles.size)
        val selected = remote.profiles.single { it.name == "Profile 60" }
        assertEquals("sb-${selected.id}", data.preferences.singboxSelectionId)
        assertEquals(selected.profileJson, data.singboxProfileJson)
        assertEquals(
            listOf(remote.profiles.single { it.name == "Profile 59" }.id, local.profiles.first().id),
            data.preferences.singboxChainProfileIds,
        )
        val outbound = JSONObject(selected.profileJson).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("node-60.example", outbound.getString("server"))
        assertFalse(outbound.getJSONObject("tls").optBoolean("insecure", false))
        assertEquals("en", data.preferences.languageTag)
        assertFalse(data.preferences.autoConnect)
        assertFalse(data.preferences.urNetworkTermsAccepted)
        assertEquals(androidBackupSettings.operaServerAddress, data.preferences.operaServerAddress)
        assertEquals("FIRST", data.preferences.operaSelection)
        assertEquals(androidBackupSettings.fptnToken, data.fptnToken)
        assertEquals("Android WARP", data.warpProfiles.single().name)
        assertEquals("H2", data.masqueTransport)
        assertNull(data.gfVpnSettings)

        // Subsequent desktop backup and restore can preserve imported local groups and exact IDs.
        val store = DesktopSubscriptionStore(directory.resolve("subscription.json"))
        store.save(data.subscriptionGroups)
        assertEquals(data.subscriptionGroups, store.load())
        val desktopArchive = DesktopBackupArchive.encrypt(data, "fixture-password".toCharArray())
        val restored = DesktopBackupArchive.decrypt(desktopArchive, "fixture-password".toCharArray())
        assertEquals(data.subscriptionGroups, restored.subscriptionGroups)
        assertEquals(data.preferences.selectedServerId, restored.preferences.selectedServerId)
        assertEquals(data.preferences.singboxSelectionId, restored.preferences.singboxSelectionId)
    }

    @Test
    fun `Android routing backup keeps portable selectors and safely drops package selectors`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "any-app", "Apps or domain", true, RoutingGroupAction.Block,
                    RoutingGroupSources(
                        processNames = listOf("org.example.app"),
                        domainSuffixes = listOf("example.org"),
                    ),
                ),
                RoutingGroup(
                    "all-app", "Apps and domain", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(
                        processNames = listOf("org.example.app"),
                        domainSuffixes = listOf("direct.example"),
                    ),
                    matchAll = true,
                ),
                RoutingGroup(
                    "domain", "Domain only", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf("plain.example")),
                ),
            ),
        )
        val bytes = portableAndroidBackup(
            transform = { data ->
                data.copy(
                    settings = data.settings.copy(
                        routingConfigJson = ru.ozero.shared.routing.RoutingConfigCodec.toJson(policy),
                    ),
                )
            },
        )

        val transfer = AndroidConnectionBackup.decode(
            bytes,
            DesktopBackupData(DesktopUserPreferences(languageTag = "en"), emptyList()),
            setOf(BackupCategory.CORE),
        )
        val restored = checkNotNull(transfer.data.routingConfig)

        assertEquals(listOf("any-app", "domain"), restored.groups.map { it.id })
        assertTrue(restored.groups.first().sources.processNames.isEmpty())
        assertEquals(listOf("example.org"), restored.groups.first().sources.domainSuffixes)
        assertEquals(1, transfer.omittedRoutingGroups)
        assertEquals(2, transfer.routingGroupsNeedingConfirmation)
    }

    @Test
    fun `routing only Android backup transfers v3 policy and survives desktop archive`() {
        val policy = RoutingPresets.russiaForAndroid()
        assertTrue(policy.groups.all { it.sources.processNames.isEmpty() })
        val bytes = portableAndroidBackup { fixture ->
            fixture.copy(
                settings = androidBackupSettings.copy(
                    fptnToken = null, operaRegion = null, operaSelection = null, operaServerAddress = null,
                    routingConfigJson = DesktopRoutingConfigJson.toJson(policy),
                ),
                warpSlots = emptyList(), singbox = null,
            )
        }
        val existingPolicy = RoutingConfig(finalAction = RoutingGroupAction.Block)
        val existing = DesktopBackupData(DesktopUserPreferences(), emptyList(), routingConfig = existingPolicy)
        val restored = AndroidConnectionBackup.decode(bytes, existing, setOf(BackupCategory.CORE)).data
        assertEquals(setOf(BackupCategory.CORE), restored.categories)
        assertEquals(policy, checkNotNull(restored.routingConfig))
        val encrypted = DesktopBackupArchive.encrypt(restored, "fixture-password".toCharArray())
        assertEquals(
            policy,
            checkNotNull(DesktopBackupArchive.decrypt(encrypted, "fixture-password".toCharArray()).routingConfig),
        )
    }

    @Test
    fun `missing or cleared Android policy preserves desktop policy and unknown policy fields fail closed`() {
        val policy = RoutingConfig(finalAction = RoutingGroupAction.Block)
        val existing = DesktopBackupData(DesktopUserPreferences(), emptyList(), routingConfig = policy)
        for (routing in listOf(null, "")) {
            val bytes = portableAndroidBackup { it.copy(settings = it.settings.copy(routingConfigJson = routing)) }
            val restored = AndroidConnectionBackup.decode(bytes, existing, setOf(BackupCategory.CORE))
            assertEquals(policy, checkNotNull(restored.data.routingConfig))
        }
        val unknown = JSONObject(DesktopRoutingConfigJson.toJson(policy)).put("future", true).toString()
        val bytes = portableAndroidBackup { it.copy(settings = it.settings.copy(routingConfigJson = unknown)) }
        assertThrows(IllegalArgumentException::class.java) {
            AndroidConnectionBackup.decode(bytes, existing, setOf(BackupCategory.CORE))
        }
        val appPolicy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    id = "android-app", name = "Android app", enabled = true,
                    action = RoutingGroupAction.Block,
                    sources = RoutingGroupSources(processNames = listOf("com.example.app")),
                ),
            ),
        )
        val appBytes = portableAndroidBackup {
            it.copy(
                settings = it.settings.copy(
                    routingConfigJson = DesktopRoutingConfigJson.toJson(appPolicy),
                ),
            )
        }
        val appTransfer = AndroidConnectionBackup.decode(appBytes, existing, setOf(BackupCategory.CORE))
        assertTrue(checkNotNull(appTransfer.data.routingConfig).groups.isEmpty())
        assertEquals(1, appTransfer.omittedRoutingGroups)
        assertEquals(1, appTransfer.routingGroupsNeedingConfirmation)
        // An unselected category cannot modify or reject the desktop policy.
        val unselected = AndroidConnectionBackup.decode(bytes, existing, setOf(BackupCategory.MASQUE))
        assertEquals(policy, checkNotNull(unselected.data.routingConfig))
    }

    @Test
    fun `omitted rows receipt covers aliases instead of falsely claiming cache truncation`() {
        assertEquals(
            "Records not transferred (duplicates or cache limit): 1.",
            DesktopStrings.get("desktop_android_backup_profiles_omitted", "en", 1),
        )
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            val one = DesktopStrings.get("desktop_android_backup_profiles_omitted", tag, 1)
            val two = DesktopStrings.get("desktop_android_backup_profiles_omitted", tag, 2)
            assertTrue(one.isNotBlank() && one != two && "%d" !in one && "%d" !in two)
        }
    }

    @Test
    fun `unsupported row outside the full cache is not imported but a protected row must be valid`() {
        val unsupported = androidRow(51).put("profile", JSONObject().put("kind", "unrecognized-portable-kind"))
        val rows = (1..50).map(::androidRow) + unsupported
        val group = androidGroup("Local", "", 1..1, false).put("profiles", JSONArray(rows))
        val catalogue = JSONObject().put("groups", JSONArray(listOf(group))).put("chain", JSONArray())
        fun archive(selected: Int): ByteArray = portableAndroidBackup {
            it.copy(singbox = BackupSingbox(catalogue.put("selected", selected).toString()))
        }
        val existing = DesktopBackupData(DesktopUserPreferences(), emptyList())
        val restored = AndroidConnectionBackup.decode(archive(50), existing, setOf(BackupCategory.CORE))
        assertEquals(50, restored.data.subscriptionGroups.single().profiles.size)
        assertEquals(1, restored.omittedProfiles)
        assertThrows(IllegalArgumentException::class.java) {
            AndroidConnectionBackup.decode(archive(51), existing, setOf(BackupCategory.CORE))
        }
    }

    @Test
    fun `automatic selection remains automatic and invalid references reject the entire transfer`() {
        val existing = DesktopBackupData(DesktopUserPreferences(), emptyList())
        val automatic = AndroidConnectionBackup.decode(portableAndroidBackup(-1), existing, setOf(BackupCategory.CORE))
        assertTrue(automatic.data.preferences.singboxAutoSelect)
        assertNull(automatic.data.singboxProfileJson)
        assertThrows(IllegalArgumentException::class.java) {
            AndroidConnectionBackup.decode(portableAndroidBackup(999), existing, setOf(BackupCategory.CORE))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AndroidConnectionBackup.decode(portableAndroidBackup(60, listOf(999)), existing, setOf(BackupCategory.CORE))
        }
    }

    @Test
    fun `WARP only transfer selects the active slot for WARP without changing other engine selection`() {
        val bytes = portableAndroidBackup { fixture ->
            val active = fixture.warpSlots.single()
            fixture.copy(
                settings = androidBackupSettings.copy(
                    fptnToken = null, operaRegion = null, operaSelection = null, operaServerAddress = null,
                ),
                singbox = null,
                warpSlots = listOf(
                    active.copy(id = UUID(0, 2).toString(), name = "Inactive fixture", isActive = false),
                    active,
                ),
            )
        }
        val original = DesktopUserPreferences(
            lastEngineId = WARP_ENGINE_ID,
            selectedServerId = WARP_PROFILE_ID_PREFIX + "previous",
            languageTag = "en",
            autoConnect = false,
        )
        val empty = DesktopBackupData(original, emptyList())
        val restored = AndroidConnectionBackup.decode(bytes, empty, setOf(BackupCategory.CORE)).data
        assertEquals(listOf("Android WARP", "Inactive fixture"), restored.warpProfiles.map { it.name })
        assertEquals(
            original.copy(selectedServerId = WARP_PROFILE_ID_PREFIX + restored.warpProfiles.first().id),
            restored.preferences,
        )
        assertFalse(restored.containsSubscriptionSection)
        assertFalse(restored.containsFptnTokenSection)
        assertNull(restored.fptnToken)
        val otherSelection = original.copy(
            lastEngineId = "singbox", selectedServerId = "sb-existing", singboxSelectionId = "sb-existing",
        )
        val other = AndroidConnectionBackup.decode(
            bytes, empty.copy(preferences = otherSelection), setOf(BackupCategory.CORE),
        ).data
        assertEquals(otherSelection, other.preferences)
        assertEquals(restored.warpProfiles.map { it.id to it.name }, other.warpProfiles.map { it.id to it.name })
        assertTrue(restored.warpProfiles.map { it.profile.render() } == other.warpProfiles.map { it.profile.render() })
    }

    @Test
    fun `duplicate ambiguous oversized or malformed WARP slot metadata refuses the entire transfer`() {
        val existing = DesktopBackupData(DesktopUserPreferences(languageTag = "en"), emptyList())
        val variations = listOf(
            "duplicate ID", "multiple active slots", "oversized catalog", "bad UUID", "blank name",
        )
        for (variant in variations) {
            val bytes = portableAndroidBackup { fixture ->
                val active = fixture.warpSlots.single()
                val slots = when (variant) {
                    "duplicate ID" -> listOf(active, active.copy(id = active.id.uppercase(), isActive = false))
                    "multiple active slots" -> listOf(active, active.copy(id = UUID(0, 2).toString()))
                    "oversized catalog" -> List(51) { id ->
                        active.copy(id = UUID(0, id.toLong() + 1).toString(), isActive = false)
                    }
                    "bad UUID" -> listOf(active.copy(id = "invalid"))
                    else -> listOf(active.copy(name = " "))
                }
                fixture.copy(warpSlots = slots)
            }
            assertThrows(IllegalArgumentException::class.java, {
                AndroidConnectionBackup.decode(bytes, existing, setOf(BackupCategory.CORE))
            }, variant)
            assertTrue(existing.warpProfiles.isEmpty())
            assertEquals("en", existing.preferences.languageTag)
        }
    }

    @Test
    fun `bad envelope and unselected connection categories never import credentials`() {
        val existing = DesktopBackupData(DesktopUserPreferences(), emptyList())
        val bytes = portableAndroidBackup()
        val changed = bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) {
            AndroidConnectionBackup.decode(changed, existing, BackupCategory.standard)
        }
        val unknown = bytes.copyOf().apply { this[4] = 2 }
        assertThrows(IllegalArgumentException::class.java) {
            AndroidConnectionBackup.decode(unknown, existing, BackupCategory.standard)
        }
        val masque = AndroidConnectionBackup.decode(bytes, existing, setOf(BackupCategory.MASQUE)).data
        assertEquals(setOf(BackupCategory.MASQUE), masque.categories)
        assertEquals("H2", masque.masqueTransport)
        assertNull(masque.fptnToken)
        assertNull(masque.preferences.operaServerAddress)
        assertTrue(masque.subscriptionGroups.isEmpty())
        assertThrows(NoPortableAndroidConnectionsException::class.java) {
            AndroidConnectionBackup.decode(bytes, existing, setOf(BackupCategory.GFVPN))
        }
    }
}

internal class MainAndroidConnectionTransferTest : MainDesktopActionFixture() {
    @Test
    fun `Android routing import skips unsafe app groups and reports the omission`() {
        val input = home.resolve("routing.ozb")
        val original = RoutingConfig(finalAction = RoutingGroupAction.Block)
        val policy = RoutingConfig(finalAction = RoutingGroupAction.Auto, privateDirect = false)
        fun writePolicy(value: RoutingConfig) {
            Files.write(
                input,
                portableAndroidBackup { fixture ->
                    fixture.copy(
                        settings = androidBackupSettings.copy(
                            fptnToken = null, operaRegion = null, operaSelection = null, operaServerAddress = null,
                            routingConfigJson = DesktopRoutingConfigJson.toJson(value),
                        ),
                        warpSlots = emptyList(),
                        singbox = null,
                    )
                },
            )
        }
        with(desktop) {
            ui = DesktopAppUiOverrides()
            routingPolicyStore.saveConfig(original)
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = input.toFile()
                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password request")

                override fun confirmImportWarning(
                    title: String, message: String, continueLabel: String, cancelLabel: String,
                ): Boolean = true
            }
            writePolicy(policy)
            SwingUtilities.invokeAndWait { importDesktopBackupCategories(setOf(BackupCategory.CORE)) }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
            assertEquals(policy, routingPolicyStore.loadConfig())
            val incompatible = policy.copy(
                groups = listOf(
                    RoutingGroup(
                        "app", "App", true, RoutingGroupAction.Block,
                        RoutingGroupSources(processNames = listOf("com.example.app")),
                    ),
                ),
            )
            writePolicy(incompatible)
            SwingUtilities.invokeAndWait { importDesktopBackupCategories(setOf(BackupCategory.CORE)) }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
            val imported = policy.copy(groups = emptyList())
            assertEquals(imported, routingPolicyStore.loadConfig())
            assertTrue(
                desktopBackupMessage.orEmpty().contains(
                    DesktopStrings.get(
                        "desktop_android_backup_routing_groups_changed",
                        DesktopStrings.resolveTag(userPreferences.languageTag), 1,
                    ),
                ),
            )
        }
    }

    @Test
    fun `routing import confirms adjusted groups before commit and uses the decoded snapshot`() {
        val input = home.resolve("routing-snapshot.ozb")
        val original = RoutingConfig(finalAction = RoutingGroupAction.Block)
        val imported = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "partial-app", "App and domain", true, RoutingGroupAction.Block,
                    RoutingGroupSources(
                        processNames = listOf("com.example.app"),
                        domainSuffixes = listOf("example.org"),
                    ),
                ),
            ),
        )
        val replacement = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "replacement", "Replacement", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("replacement.example")),
                ),
            ),
        )
        fun payload(policy: RoutingConfig) = portableAndroidBackup { fixture ->
            fixture.copy(
                settings = androidBackupSettings.copy(
                    fptnToken = null, operaRegion = null, operaSelection = null, operaServerAddress = null,
                    routingConfigJson = DesktopRoutingConfigJson.toJson(policy),
                ),
                warpSlots = emptyList(),
                singbox = null,
            )
        }
        Files.write(input, payload(imported))
        val replacementBytes = payload(replacement)
        val initialDesktopPolicy = RoutingConfig(finalAction = RoutingGroupAction.Block, privateDirect = false)
        with(desktop) {
            ui = DesktopAppUiOverrides()
            routingPolicyStore.saveConfig(initialDesktopPolicy)
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = input.toFile()
                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password request")

                override fun confirmImportWarning(
                    title: String,
                    message: String,
                    continueLabel: String,
                    cancelLabel: String,
                ): Boolean {
                    assertEquals(initialDesktopPolicy, routingPolicyStore.loadConfig())
                    val language = DesktopStrings.resolveTag(userPreferences.languageTag)
                    assertEquals(DesktopStrings.get("desktop_android_backup_import_warning_title", language), title)
                    assertEquals(DesktopStrings.get("desktop_android_backup_import_continue", language), continueLabel)
                    assertEquals(DesktopStrings.get("desktop_android_backup_import_cancel", language), cancelLabel)
                    assertEquals(
                        DesktopStrings.get("desktop_android_backup_routing_groups_warning", language, 1),
                        message,
                    )
                    assertFalse(message.contains("desktop_android_backup_routing_groups_warning"))
                    Files.write(input, replacementBytes)
                    return true
                }
            }
            SwingUtilities.invokeAndWait { importDesktopBackupCategories(setOf(BackupCategory.CORE)) }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }

            val restored = checkNotNull(routingPolicyStore.loadConfig())
            assertEquals(listOf("partial-app"), restored.groups.map { it.id })
            assertTrue(restored.groups.single().sources.processNames.isEmpty())
            assertEquals(listOf("example.org"), restored.groups.single().sources.domainSuffixes)
            assertTrue(
                desktopBackupMessage.orEmpty().contains(
                    DesktopStrings.get(
                        "desktop_android_backup_routing_groups_changed",
                        DesktopStrings.resolveTag(userPreferences.languageTag),
                        1,
                    ),
                ),
            )
        }
    }

    @Test
    fun `declining routing import confirmation leaves settings unchanged`() {
        val input = home.resolve("routing-decline.ozb")
        val original = RoutingConfig(finalAction = RoutingGroupAction.Block)
        val incompatible = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "all-app", "App and domain", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(
                        processNames = listOf("com.example.app"),
                        domainSuffixes = listOf("direct.example"),
                    ),
                    matchAll = true,
                ),
            ),
        )
        Files.write(
            input,
            portableAndroidBackup { fixture ->
                fixture.copy(
                    settings = androidBackupSettings.copy(
                        fptnToken = null, operaRegion = null, operaSelection = null, operaServerAddress = null,
                        routingConfigJson = DesktopRoutingConfigJson.toJson(incompatible),
                    ),
                    warpSlots = emptyList(),
                    singbox = null,
                )
            },
        )
        with(desktop) {
            ui = DesktopAppUiOverrides()
            routingPolicyStore.saveConfig(original)
            val preferencesBefore = preferencesStore.snapshot()?.toList()
            val profilesBefore = warpProfileStore.snapshot()?.toList()
            val subscriptionsBefore = subscriptionStore.snapshot()?.toList()
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = input.toFile()
                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password request")
                override fun confirmImportWarning(
                    title: String, message: String, continueLabel: String, cancelLabel: String,
                ): Boolean = false
            }
            SwingUtilities.invokeAndWait { importDesktopBackupCategories(setOf(BackupCategory.CORE)) }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }

            assertEquals(original, routingPolicyStore.loadConfig())
            assertEquals(preferencesBefore, preferencesStore.snapshot()?.toList())
            assertEquals(profilesBefore, warpProfileStore.snapshot()?.toList())
            assertEquals(subscriptionsBefore, subscriptionStore.snapshot()?.toList())
            assertFalse(desktopBackupRecoveryRequired)
            assertEquals(
                DesktopStrings.get(
                    "desktop_android_backup_import_cancelled",
                    DesktopStrings.resolveTag(userPreferences.languageTag),
                ),
                desktopBackupMessage,
            )
        }
    }

    @Test
    fun `declining missing Android WARP routes preserves all existing settings`() {
        val input = home.resolve("warp-routes-decline.ozb")
        Files.write(input, portableAndroidBackup())
        with(desktop) {
            ui = DesktopAppUiOverrides()
            val preferencesBefore = preferencesStore.snapshot()?.toList()
            val profilesBefore = warpProfileStore.snapshot()?.toList()
            val subscriptionsBefore = subscriptionStore.snapshot()?.toList()
            var confirmed = false
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = input.toFile()
                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password request")
                override fun confirmImportWarning(
                    title: String, message: String, continueLabel: String, cancelLabel: String,
                ): Boolean {
                    val language = DesktopStrings.resolveTag(userPreferences.languageTag)
                    assertEquals(DesktopStrings.get("desktop_android_backup_warp_routes_warning", language, 1), message)
                    assertEquals(profilesBefore, warpProfileStore.snapshot()?.toList())
                    confirmed = true
                    return false
                }
            }
            SwingUtilities.invokeAndWait { importDesktopBackupCategories(setOf(BackupCategory.CORE)) }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
            assertTrue(confirmed)
            assertEquals(preferencesBefore, preferencesStore.snapshot()?.toList())
            assertEquals(profilesBefore, warpProfileStore.snapshot()?.toList())
            assertEquals(subscriptionsBefore, subscriptionStore.snapshot()?.toList())
            assertEquals(
                DesktopStrings.get(
                    "desktop_android_backup_import_cancelled", DesktopStrings.resolveTag(userPreferences.languageTag),
                ),
                desktopBackupMessage,
            )
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `importing a catalogue without a sing-box selection keeps the WARP selection on disk`(includeWarp: Boolean) {
        val input = home.resolve("catalogue.ozb")
        val oldSlot = localWarpSlot("Existing")
        val payload = portableAndroidBackup { fixture ->
            val catalogue = JSONObject(checkNotNull(fixture.singbox).json).apply { remove("selected") }
            fixture.copy(
                singbox = BackupSingbox(catalogue.toString()),
                warpSlots = if (includeWarp) fixture.warpSlots else emptyList(),
            )
        }
        Files.write(input, payload)
        with(desktop) {
            ui = DesktopAppUiOverrides()
            warpProfileStore.save(listOf(oldSlot))
            preferencesStore.save(
                DesktopUserPreferences(
                    lastEngineId = WARP_ENGINE_ID,
                    selectedServerId = WARP_PROFILE_ID_PREFIX + oldSlot.id,
                ),
            )
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = input.toFile()
                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password request")
                override fun confirmImportWarning(
                    title: String, message: String, continueLabel: String, cancelLabel: String,
                ): Boolean = true
            }
            SwingUtilities.invokeAndWait { importDesktopBackupCategories(setOf(BackupCategory.CORE)) }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
            assertEquals(listOf("Remote", "Local"), subscriptionStore.load().map { it.name })
            val slot = warpProfileStore.load().single()
            assertEquals(if (includeWarp) "Android WARP" else "Existing", slot.name)
            val stored = preferencesStore.load()
            assertEquals(WARP_ENGINE_ID, stored.lastEngineId)
            assertEquals(WARP_PROFILE_ID_PREFIX + slot.id, stored.selectedServerId)
            assertEquals(stored, userPreferences)
            assertFalse(stored.singboxAutoSelect)
            assertEquals(2, stored.singboxChainProfileIds.size)
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [49, 100])
    fun `duplicate cached rows leave room for unique profiles and protected late selections`(selected: Long) {
        val input = home.resolve("aliases.ozb")
        val rows = (1..49).map { id ->
            androidRow(1).put("id", id).put("name", "Profile $id")
        } + (50..100).map(::androidRow)
        val group = androidGroup("Local", "", 1..1, false).put("profiles", JSONArray(rows))
        val chain = if (selected == 49L) listOf(99, 100) else listOf(49, 99)
        val catalogue = JSONObject().put("groups", JSONArray(listOf(group)))
            .put("chain", JSONArray(chain)).put("selected", selected)
        Files.write(input, portableAndroidBackup { it.copy(singbox = BackupSingbox(catalogue.toString())) })
        with(desktop) {
            ui = DesktopAppUiOverrides()
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = input.toFile()
                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password request")
                override fun confirmImportWarning(
                    title: String, message: String, continueLabel: String, cancelLabel: String,
                ): Boolean = true
            }
            SwingUtilities.invokeAndWait { importDesktopBackupCategories(setOf(BackupCategory.CORE)) }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
            val stored = subscriptionStore.load().single()
            assertEquals(100, stored.serverCount)
            val expected = listOf(1) + (50..96) + listOf(99, 100)
            assertEquals(expected.map { "Profile $it" }, stored.profiles.map { it.name })
            val selectedName = "Profile ${if (selected == 49L) 1 else selected}"
            val selectedRow = stored.profiles.single { it.name == selectedName }
            val preferences = preferencesStore.load()
            assertEquals(SINGBOX_PROFILE_ID_PREFIX + selectedRow.id, preferences.singboxSelectionId)
            assertEquals(
                chain.map { id -> stored.profiles.single { it.name == "Profile ${if (id == 49) 1 else id}" }.id },
                preferences.singboxChainProfileIds,
            )
            assertEquals(stored, subscriptionGroups.single())
            assertEquals(selectedRow.profileJson, profile?.sourceJson)
            val omitted = DesktopStrings.get(
                "desktop_android_backup_profiles_omitted",
                DesktopStrings.resolveTag(userPreferences.languageTag),
                50,
            )
            assertTrue(desktopBackupMessage.orEmpty().contains(omitted), desktopBackupMessage)
        }
    }

    @Test
    fun `ordinary import commits authentic Android file without asking for a desktop password`() {
        val input = home.resolve("android.ozb")
        Files.write(input, portableAndroidBackup())
        with(desktop) {
            ui = DesktopAppUiOverrides()
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = input.toFile().also { assertFalse(save) }
                override fun requestPassword(confirm: Boolean): CharArray? =
                    error("Android archive has no personal desktop password")
                override fun confirmImportWarning(
                    title: String, message: String, continueLabel: String, cancelLabel: String,
                ): Boolean = true
            }
            SwingUtilities.invokeAndWait { importDesktopBackup() }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
            assertFalse(desktopBackupRecoveryRequired)
            assertTrue(desktopBackupMessage.orEmpty().contains("Android"), desktopBackupMessage)
            assertEquals(2, subscriptionGroups.size)
            val remote = subscriptionGroups.first()
            val chosen = remote.profiles.single { it.name == "Profile 60" }
            assertEquals("sb-${chosen.id}", userPreferences.singboxSelectionId)
            assertEquals(subscriptionGroups, subscriptionStore.load())
            assertEquals(androidBackupSettings.fptnToken, fptnTokenStore.load()?.rawToken)
            assertEquals(byeDpiSettings, byeDpiSettingsStore.load())
            assertEquals("Saved fixture", byeDpiSettings.savedStrategies.single().name)
            assertEquals(chosen.profileJson, profile?.sourceJson)
            assertFalse(userPreferences.autoConnect)
            assertFalse(userPreferences.urNetworkTermsAccepted)
            assertNull(policyRuntime.currentPolicySession)
            val local = subscriptionGroups.last()
            val snapshot = subscriptionStore.snapshot()
            SwingUtilities.invokeAndWait { refreshSubscription(local.id, null) }
            assertNull(refreshingSubscriptionId)
            assertEquals(subscriptionGroups, subscriptionStore.load())
            val damaged = portableAndroidBackup().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            Files.write(input, damaged)
            SwingUtilities.invokeAndWait { importDesktopBackup() }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
            assertEquals(
                ru.ozero.desktop.settings.DesktopStrings.get(
                    "desktop_android_backup_invalid",
                    ru.ozero.desktop.settings.DesktopStrings.resolveTag(
                        userPreferences.languageTag,
                    ),
                ),
                desktopBackupMessage,
            )
            org.junit.jupiter.api.Assertions.assertArrayEquals(snapshot, subscriptionStore.snapshot())
            assertEquals(chosen.profileJson, profile?.sourceJson)
        }
    }
}
