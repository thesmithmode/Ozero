package ru.ozero.corebackup

internal object BackupSerializerFixtures {
    val fullBackupSettings = BackupSettings(
        splitMode = "ALLOWLIST",
        ipv6Enabled = true,
        autoStart = false,
        manualEngine = "WARP",
        bydpiWinningArgs = "--fast",
        urnetworkEnabled = true,
        urnetworkJwt = "urn-jwt",
        customDnsServers = "1.1.1.1,8.8.8.8",
        hostsMode = "CUSTOM",
        hostsList = "example.com",
        uiLocaleTag = "ru-RU",
        appMode = "VPN",
        engineAutoPriority = "WARP,URNETWORK",
        trafficMode = "TUN",
        bydpiUseUiMode = true,
        bydpiUiSettingsJson = "{\"enabled\":true}",
        bydpiDefaultAccepted = false,
        urnetworkCountryCode = "DE",
        fptnToken = "token",
        operaRegion = "AM",
        operaSelection = "first",
        operaServerAddress = "example.com,192.0.2.7:443",
    )

    private val fullBackupUrnetwork = BackupUrnetwork(
        byJwt = "by-jwt",
        byClientJwt = "client-jwt",
        devicePubkey = "device-pub",
        deviceSeed = "device-seed",
        deviceNetworkName = "main",
        windowType = "QUALITY",
        fixedIpSize = true,
        allowDirect = false,
        provideEnabled = true,
        provideControlMode = "ALWAYS",
        provideNetworkMode = "PUBLIC",
        selectedLocation = BackupUrnetworkLocation(
            countryCode = "DE",
            region = "Bavaria",
            city = "Munich",
        ),
    )

    val fullBackupWarpSlot = BackupWarpSlot(
        id = "slot-1",
        name = "Main",
        isActive = true,
        privateKey = "priv",
        publicKey = "pub",
        peerPublicKey = "peer-pub",
        peerEndpoint = "1.2.3.4:2408",
        interfaceAddressV4 = "172.16.0.2/32",
        interfaceAddressV6 = "2606:4700:110:8462::2/128",
        accountLicense = "license",
        mtu = 1280,
        dnsServers = listOf("1.1.1.1", "1.0.0.1"),
        keepaliveSeconds = 25,
        awgJc = 1,
        awgJmin = 2,
        awgJmax = 3,
        awgS1 = 4,
        awgS2 = 5,
        awgH1 = 6L,
        awgH2 = 7L,
        awgH3 = 8L,
        awgH4 = 9L,
        awgS3 = 10,
        awgS4 = 11,
        awgI1 = 12,
        awgI2 = 13,
        awgI3 = 14,
        awgI4 = 15,
        awgI5 = 16,
        awgI1Hex = "0c",
        awgI2Hex = "0d",
        awgI3Hex = "0e",
        awgI4Hex = "0f",
        awgI5Hex = "10",
    )

    val fullBackupStrategy = BackupStrategy(
        settings = BackupStrategySettings(
            requestsPerDomain = 2,
            concurrentLimit = 3,
            timeoutSeconds = 4,
            delayBetweenMs = 500L,
            useCustomStrategies = true,
            customStrategies = "alpha",
            evolutionMode = true,
            evolutionPopulationSize = 5,
            evolutionMaxGenerations = 6,
            evolutionMutationRate = 0.7f,
            evolutionEliteCount = 1,
            evolutionTargetFitness = 0.9f,
        ),
        domainLists = listOf(
            BackupDomainList(
                id = "dl-1",
                name = "List",
                domains = listOf("one.example", "two.example"),
                isActive = true,
                isBuiltIn = false,
            ),
        ),
        savedStrategies = listOf(
            BackupSavedStrategy(
                id = "ss-1",
                command = "cmd",
                name = "Saved",
                isPinned = true,
            ),
        ),
    )

    val fullBackupData = AppBackupData(
        version = AppBackupData.CURRENT_VERSION,
        exportedAt = "2026-06-05T10:11:12Z",
        settings = fullBackupSettings,
        urnetwork = fullBackupUrnetwork,
        warpSlots = listOf(fullBackupWarpSlot),
        splitRules = listOf(
            BackupSplitRule(packageName = "com.example.app", isExcluded = true),
        ),
        strategy = fullBackupStrategy,
    )

    val minimalBackupData = AppBackupData(
        exportedAt = "2026-06-05T10:11:12Z",
        settings = BackupSettings(null, null, null, null, null, null, null, null, null, null, null, null),
        urnetwork = BackupUrnetwork(),
        warpSlots = emptyList(),
        splitRules = emptyList(),
    )
}
