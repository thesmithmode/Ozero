param([Parameter(Mandatory = $true)][string[]]$ResultsDirectories, [switch]$ResultsComplete)

$ErrorActionPreference = 'Stop'
$classes = [System.Collections.Generic.Dictionary[string, object]]::new([StringComparer]::Ordinal)
$settings = [System.Xml.XmlReaderSettings]::new()
$settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
$settings.XmlResolver = $null
$allowedClasses = [System.Collections.Generic.Dictionary[string, string]]::new([StringComparer]::Ordinal)
$allowedClasses.Add('ru.ozero.desktop.settings.DesktopSubscriptionStoreTest', 'DesktopSubscriptionStoreTest')
$allowedClasses.Add('ru.ozero.desktop.settings.DesktopSubscriptionXhttpRefreshTest', 'DesktopSubscriptionXhttpRefreshTest')
$allowedClasses.Add('ru.ozero.desktop.settings.DesktopProviderIsolationTest', 'DesktopProviderIsolationTest')
$allowedClasses.Add('ru.ozero.desktop.settings.DesktopManualImportLimitsTest', 'DesktopManualImportLimitsTest')
$allowedClasses.Add('ru.ozero.desktop.settings.DesktopLargeBackupGroupTest', 'DesktopLargeBackupGroupTest')
$allowedClasses.Add('ru.ozero.desktop.settings.DesktopSubscriptionRefreshBatchTest', 'DesktopSubscriptionRefreshBatchTest')
$allowedClasses.Add('ru.ozero.desktop.MainSubscriptionRefreshActionsTest', 'MainSubscriptionRefreshActionsTest')
$allowedClasses.Add('ru.ozero.desktop.DesktopSilentSubscriptionRefreshTest', 'DesktopSilentSubscriptionRefreshTest')
$allowedClasses.Add('ru.ozero.desktop.AndroidXhttpBackupRestoreTest', 'AndroidXhttpBackupRestoreTest')
$allowedClasses.Add('ru.ozero.desktop.DesktopSingboxFileGroupImportTest', 'DesktopSingboxFileGroupImportTest')
$allowedClasses.Add('ru.ozero.desktop.DesktopXhttpChainStartupTest', 'DesktopXhttpChainStartupTest')
$allowedClasses.Add('ru.ozero.desktop.DesktopLocalGroupRefreshRegressionTest', 'DesktopLocalGroupRefreshRegressionTest')
$allowedClasses.Add('ru.ozero.desktop.DesktopGfVpnBackupTest', 'DesktopGfVpnBackupTest')
$allowedClasses.Add('ru.ozero.desktop.ModernSubscriptionImportTest', 'ModernSubscriptionImportTest')
$allowedClasses.Add('ru.ozero.desktop.settings.DesktopSingboxShareLinkImporterTest', 'DesktopSingboxShareLinkImporterTest')
$allowedClasses.Add('ru.ozero.desktop.settings.DesktopShareImportSafetyRoundTripTest', 'DesktopShareImportSafetyRoundTripTest')
$allowedClasses.Add('ru.ozero.desktop.AndroidConnectionBackupTest', 'AndroidConnectionBackupTest')
$allowedClasses.Add('ru.ozero.desktop.AndroidPortableBackupBoundaryTest', 'AndroidPortableBackupBoundaryTest')
$allowedClasses.Add('ru.ozero.desktop.AndroidManualProfileBackupTest', 'AndroidManualProfileBackupTest')
$allowedClasses.Add('ru.ozero.desktop.AndroidXhttpBackupTransferTest', 'AndroidXhttpBackupTransferTest')
$allowedClasses.Add('ru.ozero.desktop.engines.singbox.ImportedXhttpPolicyTunCleanupTest', 'ImportedXhttpPolicyTunCleanupTest')
$allowedClasses.Add('ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfigProtocolTest', 'SingboxPolicyTunConfigProtocolTest')
$allowedClasses.Add('ru.ozero.desktop.engines.gfvpn.ImportedXhttpRuntimeTest', 'ImportedXhttpRuntimeTest')
$allowedClasses.Add('ru.ozero.desktop.engines.gfvpn.GfVpnShareLinksTest', 'GfVpnShareLinksTest')
$allowedClasses.Add('ru.ozero.desktop.engines.gfvpn.GfVpnWireGuardImportTest', 'GfVpnWireGuardImportTest')
$counts = [System.Collections.Generic.Dictionary[string, object]]::new([StringComparer]::Ordinal)
$invalidReport = $false
$reportCount = 0
$seenClasses = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)

foreach ($directory in $ResultsDirectories) {
    if (-not (Test-Path -LiteralPath $directory -PathType Container)) { $invalidReport = $true; continue }
    foreach ($file in Get-ChildItem -LiteralPath $directory -Filter 'TEST-*.xml' -File) {
        $reportCount++
        $reader = $null
        try {
            $reader = [System.Xml.XmlReader]::Create($file.FullName, $settings)
            $document = [System.Xml.XmlDocument]::new()
            $document.XmlResolver = $null
            $document.Load($reader)
            $suite = $document.DocumentElement
            if ($null -eq $suite -or $suite.get_Name() -cne 'testsuite') { $invalidReport = $true; continue }
            $cases = @($suite.SelectNodes('testcase'))
            $actual = @{ tests = $cases.Count; failures = 0; errors = 0; skipped = 0 }
            foreach ($case in $cases) {
                $statuses = @($case.SelectNodes('failure|error|skipped'))
                if ($statuses.Count -gt 1) { $invalidReport = $true }
                foreach ($status in $statuses) {
                    switch ($status.get_Name()) {
                        'failure' { $actual.failures++ }
                        'error' { $actual.errors++ }
                        'skipped' { $actual.skipped++ }
                    }
                }
            }
            foreach ($attribute in @('tests', 'failures', 'errors', 'skipped')) {
                $value = $suite.GetAttribute($attribute)
                $expected = 0
                if ($value -notmatch '^[0-9]+$' -or -not [int]::TryParse($value, [ref]$expected) -or
                        $expected -ne $actual[$attribute]) { $invalidReport = $true }
            }
            $fileClass = $file.Name.Substring(5, $file.Name.Length - 9)
            $suiteClass = $null
            foreach ($allowedClass in $allowedClasses.Keys) {
                if ($null -ne $suite.SelectSingleNode("self::testsuite[@name='$allowedClass']")) {
                    $suiteClass = $allowedClass
                    break
                }
            }
            if (($null -ne $suiteClass -or $allowedClasses.ContainsKey($fileClass)) -and
                    $suiteClass -cne $fileClass) { $invalidReport = $true }
            if ($allowedClasses.ContainsKey($fileClass) -and -not $seenClasses.Add($fileClass)) {
                $invalidReport = $true
            }
            foreach ($case in $document.SelectNodes('//testcase')) {
                $name = $case.GetAttribute('classname')
                if ($allowedClasses.ContainsKey($fileClass) -and $name -cne $fileClass) { $invalidReport = $true }
                if ($allowedClasses.ContainsKey($name)) {
                    if ($name -cne $fileClass -or $case.ParentNode -ne $suite) { $invalidReport = $true; continue }
                    if (-not $counts.ContainsKey($name)) {
                        $counts[$name] = [pscustomobject]@{ Passed = 0; Failed = 0; Skipped = 0 }
                    }
                    if ($case.SelectSingleNode('failure|error')) { $counts[$name].Failed++ }
                    elseif ($case.SelectSingleNode('skipped')) { $counts[$name].Skipped++ }
                    else { $counts[$name].Passed++ }
                }
                if ($name -notmatch '^[A-Za-z0-9_.$]+$') { continue }
                $seconds = 0.0
                if (-not [double]::TryParse($case.GetAttribute('time'), [Globalization.NumberStyles]::Float,
                        [Globalization.CultureInfo]::InvariantCulture, [ref]$seconds)) { continue }
                if ($seconds -lt 0 -or [double]::IsNaN($seconds) -or [double]::IsInfinity($seconds)) { continue }
                if (-not $classes.ContainsKey($name)) {
                    $classes[$name] = [pscustomobject]@{ Class = $name; Seconds = 0.0; Count = 0 }
                }
                $classes[$name].Seconds += $seconds
                $classes[$name].Count++
            }
        } catch [System.Xml.XmlException] {
            $invalidReport = $true
            continue
        } finally {
            if ($null -ne $reader) { $reader.Dispose() }
        }
    }
}

if ($classes.Count -gt 0) {
    $lines = @('### Slowest test classes', '', '| Class | Seconds | Tests |', '| --- | ---: | ---: |')
    $slowest = @($classes.Values | Sort-Object Seconds -Descending | Select-Object -First 10)
    foreach ($entry in $slowest) {
        $seconds = $entry.Seconds.ToString('F2', [Globalization.CultureInfo]::InvariantCulture)
        $lines += "| $($entry.Class) | $seconds | $($entry.Count) |"
    }
    $lines | Add-Content -LiteralPath $env:GITHUB_STEP_SUMMARY -Encoding utf8
}

if (-not $ResultsComplete -or $invalidReport -or $reportCount -eq 0) {
    Write-Output 'COUNT INCOMPLETE'
} elseif ($counts.Count -eq 0) {
    Write-Output 'COUNT NO_MATCHES'
} else {
    Write-Output 'COUNT OBSERVED_ONLY'
    foreach ($name in @($counts.Keys | Sort-Object)) {
        $entry = $counts[$name]
        Write-Output "COUNT $($allowedClasses[$name]) passed=$($entry.Passed) failed=$($entry.Failed) skipped=$($entry.Skipped)"
    }
}
