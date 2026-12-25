function Test-OzeroPackage {
    param(
        [Parameter(Mandatory = $true)][string]$Root,
        [Parameter(Mandatory = $true)][string]$ExpectedManifestSha256,
        [Parameter(Mandatory = $true)][string]$ExpectedThumbprint,
        [string]$ManifestPath
    )
    if ($ExpectedManifestSha256 -notmatch '^[A-Fa-f0-9]{64}$') { throw 'A release-pinned package manifest SHA-256 is required.' }
    if ($ExpectedThumbprint -notmatch '^[A-Fa-f0-9]{40,64}$') { throw 'A pinned signing certificate thumbprint is required.' }
    $rootItem = Get-Item -LiteralPath $Root -Force -ErrorAction Stop
    if (($rootItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw 'Package root cannot be a reparse point.'
    }
    $resolvedRoot = (Resolve-Path -LiteralPath $Root -ErrorAction Stop).Path
    $manifestPath = if ($ManifestPath) { $ManifestPath } else { Join-Path $resolvedRoot 'package.sha256' }
    if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) { throw 'The packaged runtime manifest is missing.' }
    $actualManifestHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $manifestPath).Hash
    if ($actualManifestHash -ne $ExpectedManifestSha256.ToUpperInvariant()) { throw 'Package manifest hash does not match release metadata.' }
    foreach ($item in Get-ChildItem -LiteralPath $resolvedRoot -Force -Recurse) {
        if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Package contains a reparse point: $($item.FullName)"
        }
    }
    $expected = @{}
    foreach ($line in Get-Content -LiteralPath $manifestPath) {
        if ($line -notmatch '^([A-Fa-f0-9]{64})  (.+)$') { throw 'Package manifest format is invalid.' }
        $relative = $Matches[2].Replace('\', '/')
        if ([IO.Path]::IsPathRooted($relative) -or $relative.Split('/') -contains '..' -or $relative -eq 'package.sha256') {
            throw 'Package manifest contains an invalid relative path.'
        }
        if ($expected.ContainsKey($relative)) { throw 'Package manifest contains a duplicate path.' }
        $expected[$relative] = $Matches[1].ToUpperInvariant()
    }
    $actual = @{}
    foreach ($file in Get-ChildItem -LiteralPath $resolvedRoot -File -Force -Recurse) {
        $relative = $file.FullName.Substring($resolvedRoot.Length).TrimStart([char]'\', [char]'/').Replace('\', '/')
        if ($relative -eq 'package.sha256') { continue }
        $actual[$relative] = (Get-FileHash -Algorithm SHA256 -LiteralPath $file.FullName).Hash
    }
    if ($actual.Count -ne $expected.Count) { throw 'Package file set does not match its release manifest.' }
    foreach ($relative in $expected.Keys) {
        if (-not $actual.ContainsKey($relative) -or $actual[$relative] -ne $expected[$relative]) {
            throw "Package file digest does not match release manifest: $relative"
        }
    }
    $exe = Join-Path $resolvedRoot 'Ozero.exe'
    if (-not $actual.ContainsKey('Ozero.exe')) { throw 'The packaged Windows launcher Ozero.exe is missing.' }
    $signature = Get-AuthenticodeSignature -LiteralPath $exe
    if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Thumbprint -ne $ExpectedThumbprint.ToUpperInvariant()) {
        throw 'Ozero.exe signature does not match the pinned publisher certificate.'
    }
}

# Program Files is a machine-wide installation. Query both MSI registry views;
# inaccessible or ambiguous entries are errors, never proof of standalone ownership.
function Get-OzeroMsiProductCode {
    if (-not [Environment]::Is64BitProcess) {
        throw 'A 64-bit PowerShell process is required to inspect Ozero MSI ownership. Preserve the installation and retry from 64-bit PowerShell.'
    }
    $codes = @()
    $expectedLocation = (Join-Path $env:ProgramFiles 'Ozero').TrimEnd([char]'\', [char]'/')
    try {
        foreach ($key in @(
            'Registry::HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall',
            'Registry::HKEY_LOCAL_MACHINE\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall'
        )) {
            foreach ($entry in Get-ChildItem -LiteralPath $key -ErrorAction Stop) {
                $product = Get-ItemProperty -LiteralPath $entry.PSPath -ErrorAction Stop
                $location = [string]$product.InstallLocation
                $ownsLocation = $location -and [string]::Equals(
                    $location.TrimEnd([char]'\', [char]'/'), $expectedLocation, [StringComparison]::OrdinalIgnoreCase
                )
                if ($product.DisplayName -ne 'Ozero') {
                    if ($ownsLocation -or ([string]$product.DisplayName -match '^Ozero\s')) {
                        throw 'An ambiguous Ozero product registration exists; preserve the installation and inspect Windows Apps and Features.'
                    }
                    continue
                }
                if ($product.WindowsInstaller -ne 1 -or
                    $entry.PSChildName -notmatch '^\{[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}\}$') {
                    throw 'An ambiguous Ozero product registration exists; preserve the installation and inspect Windows Apps and Features.'
                }
                $codes += $entry.PSChildName
            }
        }
    } catch {
        throw "Could not verify Ozero MSI ownership; preserve the installation and inspect Windows Apps and Features. $($_.Exception.Message)"
    }
    if ($codes.Count -gt 1) { throw 'Multiple Ozero MSI registrations exist; preserve them and inspect Windows Apps and Features.' }
    if ($codes.Count -eq 1) { return $codes[0] }
    return $null
}

function Get-OzeroServiceRuntimeSnapshot {
    param([Parameter(Mandatory = $true)][string]$Name)
    $service = Get-CimInstance -ClassName Win32_Service -Filter "Name='$Name'" -ErrorAction Stop
    if (-not $service) { throw "Windows service does not exist: $Name" }
    $process = $null
    if ($service.ProcessId -gt 0) {
        $process = Get-CimInstance -ClassName Win32_Process -Filter "ProcessId=$($service.ProcessId)" -ErrorAction SilentlyContinue
    }
    $snapshot = [PSCustomObject]@{
        Name = $service.Name
        State = $service.State
        ProcessId = $service.ProcessId
        ImagePath = $service.PathName
        ProcessImagePath = if ($process) { $process.ExecutablePath } else { $null }
    }
    Write-Host ("Ozero service runtime: " + ($snapshot | ConvertTo-Json -Compress))
    return $snapshot
}

function Wait-OzeroServiceTransition {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        [Parameter(Mandatory = $true)][ValidateSet('Stopped', 'Running')][string]$ExpectedStatus,
        [Parameter(Mandatory = $true)][int]$TimeoutSeconds,
        [string]$ExpectedImagePath
    )
    $service = Get-Service -Name $Name -ErrorAction Stop
    $initialStatus = [string]$service.Status
    try {
        $service.WaitForStatus($ExpectedStatus, [TimeSpan]::FromSeconds($TimeoutSeconds))
    } catch {
        $failureMessage = $_.Exception.Message
        $snapshotObject = try {
            Get-OzeroServiceRuntimeSnapshot -Name $Name
        } catch {
            $null
        }
        $snapshot = if ($snapshotObject) {
            $snapshotObject | ConvertTo-Json -Compress
        } else {
            'service snapshot unavailable'
        }
        $recoveryLog = Join-Path $env:ProgramData 'Ozero/NetworkService/service-diagnostics.log'
        $startupStageFile = Join-Path $env:ProgramData 'Ozero/NetworkService/startup-stage.txt'
        $startupStage = 'No current startup stage was recorded.'
        try {
            if ($ExpectedStatus -eq 'Running' -and (Test-Path -LiteralPath $startupStageFile -PathType Leaf)) {
                $startupStage = (Get-Content -LiteralPath $startupStageFile -TotalCount 1).Trim()
            }
        } catch {
            $startupStage = "Startup stage unavailable: $($_.Exception.Message)"
        }
        $startupDiagnostics = "Current recovery stage: $startupStage"
        try {
            if ($ExpectedStatus -eq 'Running' -and (Test-Path -LiteralPath $recoveryLog -PathType Leaf)) {
                $startupDiagnostics += "`n" + ((Get-Content -LiteralPath $recoveryLog -Tail 40) -join "`n")
            } else {
                $startupDiagnostics += "`nNo service recovery failure record was written."
            }
        } catch {
            $startupDiagnostics += "`nRecovery log unavailable: $($_.Exception.Message)"
        }
        $serviceProcessId = if ($snapshotObject) { [int]$snapshotObject.ProcessId } else { 0 }
        if ($ExpectedStatus -eq 'Running' -and $serviceProcessId -gt 0) {
            $jcmd = Join-Path $env:JAVA_HOME 'bin/jcmd.exe'
            if (Test-Path -LiteralPath $jcmd -PathType Leaf) {
                $tempRoot = if ($env:RUNNER_TEMP) { $env:RUNNER_TEMP } else { $env:TEMP }
                $stdoutPath = Join-Path $tempRoot 'ozero-service-startup-jcmd.out'
                $stderrPath = Join-Path $tempRoot 'ozero-service-startup-jcmd.err'
                try {
                    $dumpProcess = Start-Process -FilePath $jcmd `
                        -ArgumentList @([string]$serviceProcessId, 'Thread.print') `
                        -PassThru -RedirectStandardOutput $stdoutPath -RedirectStandardError $stderrPath
                    if ($dumpProcess.WaitForExit(10000)) {
                        $threadDump = (
                            Get-Content -LiteralPath $stdoutPath, $stderrPath -Tail 160 -ErrorAction SilentlyContinue
                        ) -join "`n"
                        if ($threadDump.Length -gt 8000) { $threadDump = $threadDump.Substring(0, 8000) }
                        $startupDiagnostics += "`nJVM thread dump:`n$threadDump"
                    } else {
                        $dumpProcess.Kill()
                        $startupDiagnostics += (
                            "`njcmd timed out while inspecting service PID " + "$serviceProcessId."
                        )
                    }
                } catch {
                    $startupDiagnostics += (
                        "`njcmd could not inspect service PID " +
                            "$($serviceProcessId): $($_.Exception.Message)"
                    )
                } finally {
                    Remove-Item -LiteralPath $stdoutPath, $stderrPath -Force -ErrorAction SilentlyContinue
                }
            }
        }
        throw (
            "Service transition $initialStatus -> $ExpectedStatus timed out after " +
                "$TimeoutSeconds seconds. Runtime: $snapshot. Startup diagnostics: " +
                "$startupDiagnostics. $failureMessage"
        )
    }
    $snapshot = Get-OzeroServiceRuntimeSnapshot -Name $Name
    if ($ExpectedImagePath) {
        $expectedCommand = '"{0}" --windows-network-service' -f $ExpectedImagePath
        if (-not [string]::Equals($expectedCommand, $snapshot.ImagePath.Trim(), [StringComparison]::OrdinalIgnoreCase)) {
            throw "OzeroNetworkBroker is configured with '$($snapshot.ImagePath)'; expected '$expectedCommand'."
        }
    }
    if ($ExpectedImagePath -and $snapshot.ProcessImagePath) {
        $expectedPath = [IO.Path]::GetFullPath($ExpectedImagePath)
        $actualPath = [IO.Path]::GetFullPath($snapshot.ProcessImagePath)
        if (-not [string]::Equals($expectedPath, $actualPath, [StringComparison]::OrdinalIgnoreCase)) {
            throw "OzeroNetworkBroker PID $($snapshot.ProcessId) is running '$actualPath'; expected '$expectedPath'."
        }
    }
    return $snapshot
}

function Stop-OzeroService {
    param([Parameter(Mandatory = $true)][string]$Name)
    $snapshot = Get-OzeroServiceRuntimeSnapshot -Name $Name
    if ($snapshot.State -eq 'Stopped') { return }
    try {
        Stop-Service -Name $Name -Force
    } catch {
        $failureMessage = $_.Exception.Message
        $runtime = try {
            Get-OzeroServiceRuntimeSnapshot -Name $Name | ConvertTo-Json -Compress
        } catch {
            "service snapshot unavailable: $($_.Exception.Message)"
        }
        throw "Stop request failed for service state $($snapshot.State). Runtime: $runtime. $failureMessage"
    }
    Wait-OzeroServiceTransition -Name $Name -ExpectedStatus 'Stopped' -TimeoutSeconds 60 | Out-Null
}

function Set-OzeroInstallAcl {
    param([Parameter(Mandatory = $true)][string]$InstallDirectory)
    # The desktop UI runs in the active console session with a restricted token.
    # INTERACTIVE keeps access read/execute only for users who can launch that UI.
    # Grant the tree before removing the Program Files inherited ACEs from its root.
    # Doing both recursively in one icacls pass removes access while it is still walking.
    & icacls.exe $InstallDirectory /grant:r `
        '*S-1-5-18:(OI)(CI)(F)' '*S-1-5-32-544:(OI)(CI)(F)' '*S-1-5-4:(OI)(CI)(RX)' /T /C | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not secure the installed Ozero runtime tree.' }
    & icacls.exe $InstallDirectory /inheritance:r | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not remove inherited permissions from the installed Ozero runtime root.' }
    & icacls.exe $InstallDirectory /setowner '*S-1-5-18' /T /C | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not set the installed Ozero runtime owner.' }
}

function Set-OzeroServiceDataAcl {
    param([Parameter(Mandatory = $true)][string]$DataDirectory)
    $dataRoot = Split-Path -Parent $DataDirectory
    foreach ($directory in @($dataRoot, $DataDirectory)) {
        if (-not (Test-Path -LiteralPath $directory)) {
            New-Item -ItemType Directory -Path $directory -ErrorAction Stop | Out-Null
        }
        $dataItem = Get-Item -LiteralPath $directory -Force -ErrorAction Stop
        if (($dataItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Service data directory cannot be a reparse point: $directory"
        }
        & icacls.exe $directory /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)(F)' '*S-1-5-32-544:(OI)(CI)(F)' | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Could not secure service data directory: $directory" }
        & icacls.exe $directory /setowner '*S-1-5-18' | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Could not set service data directory owner: $directory" }
    }
}

Export-ModuleMember -Function @(
    'Test-OzeroPackage',
    'Get-OzeroMsiProductCode',
    'Get-OzeroServiceRuntimeSnapshot',
    'Wait-OzeroServiceTransition',
    'Stop-OzeroService',
    'Set-OzeroInstallAcl',
    'Set-OzeroServiceDataAcl'
)
