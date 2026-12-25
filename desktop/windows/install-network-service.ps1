param(
    [Parameter(Mandatory = $true)][string]$ExpectedThumbprint,
    [Parameter(Mandatory = $true)][string]$ExpectedPackageManifestSha256,
    [switch]$Standalone
)
$ErrorActionPreference = 'Stop'

function Assert-PinnedSignature([string]$Path) {
    if ($ExpectedThumbprint -notmatch '^[A-Fa-f0-9]{40,64}$') { throw 'A pinned signing certificate thumbprint is required.' }
    $signature = Get-AuthenticodeSignature -LiteralPath $Path
    if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Thumbprint -ne $ExpectedThumbprint.ToUpperInvariant()) {
        throw "Installer component signature does not match the pinned publisher: $Path"
    }
}

Assert-PinnedSignature $PSCommandPath
Assert-PinnedSignature (Join-Path $PSScriptRoot 'NetworkServicePackage.psm1')
Import-Module (Join-Path $PSScriptRoot 'NetworkServicePackage.psm1') -Force

function Assert-Administrator {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = [Security.Principal.WindowsPrincipal]::new($identity)
    if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
        throw 'Run this installer from an elevated administrator terminal.'
    }
}

Assert-Administrator
Assert-OzeroProtectedParent -Path $env:ProgramFiles
$packageRoot = Join-Path $PSScriptRoot 'package'
Test-OzeroPackage -Root $packageRoot -ExpectedManifestSha256 $ExpectedPackageManifestSha256 -ExpectedThumbprint $ExpectedThumbprint

$runtimeName = if ($Standalone) { 'OzeroServiceApp' } else { 'Ozero' }
$installDir = Join-Path $env:ProgramFiles $runtimeName
$serviceExe = Join-Path $installDir 'Ozero.exe'
$dataDir = Join-Path $env:ProgramData 'Ozero\NetworkService'
$dataRoot = Split-Path -Parent $dataDir
Assert-OzeroSafeAncestors -Path $installDir
Assert-OzeroSafeAncestors -Path $dataRoot
if (Test-Path -LiteralPath $dataRoot) { Assert-OzeroSafeTree -Root $dataRoot }
$installDirectoryExisted = Test-Path -LiteralPath $installDir
if ($installDirectoryExisted) { Assert-OzeroSafeTree -Root $installDir }
$existing = Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue
if ($existing) {
    throw 'The Ozero network service already exists. Preserve it and use the signed updater.'
}
$installDirectoryCreated = $false
$runtimeMarker = Join-Path $dataDir 'installed-runtime-owner.txt'
$msiMarker = Join-Path $dataDir 'installed-msi-owner.txt'
$msiMarkerCreated = $false
$msiProductCode = Get-OzeroMsiProductCode
if ($Standalone -and $msiProductCode) {
    throw 'An Ozero MSI registration exists. Preserve it and use its original installer.'
}
if (-not $installDirectoryExisted -and $msiProductCode) {
    throw 'An Ozero MSI registration exists without its runtime. Preserve it and repair the MSI installation.'
}
if (Test-Path -LiteralPath $runtimeMarker) {
    throw 'A service-owned runtime marker already exists. Preserve it and resolve the previous installation before continuing.'
}
if (Test-Path -LiteralPath $msiMarker) {
    throw 'A previous MSI ownership marker exists; preserve it and resolve the previous service installation.'
}
if ($installDirectoryExisted) {
    if (-not (Test-Path -LiteralPath (Join-Path $installDir 'Ozero.exe') -PathType Leaf) -or
        -not (Test-Path -LiteralPath (Join-Path $installDir 'app') -PathType Container)) {
        throw 'The existing Ozero installation is incomplete; preserve it and repair it before installing the service.'
    }
    Test-OzeroPackage `
        -Root $installDir `
        -ManifestPath (Join-Path $packageRoot 'package.sha256') `
        -ExpectedManifestSha256 $ExpectedPackageManifestSha256 `
        -ExpectedThumbprint $ExpectedThumbprint
}
$serviceCreated = $false
try {
    if (-not $installDirectoryExisted) {
        New-Item -ItemType Directory -Path $installDir -ErrorAction Stop | Out-Null
        $installRoot = Get-Item -LiteralPath $installDir -Force -ErrorAction Stop
        if (($installRoot.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw 'Installation root cannot be a reparse point.'
        }
        $installDirectoryCreated = $true
        Get-ChildItem -LiteralPath $packageRoot -Force | Copy-Item -Destination $installDir -Recurse -Force
    }
    Set-OzeroInstallAcl -InstallDirectory $installDir
    if ($installDirectoryExisted) {
        Test-OzeroPackage `
            -Root $installDir `
            -ManifestPath (Join-Path $packageRoot 'package.sha256') `
            -ExpectedManifestSha256 $ExpectedPackageManifestSha256 `
            -ExpectedThumbprint $ExpectedThumbprint
    } else {
        Test-OzeroPackage -Root $installDir -ExpectedManifestSha256 $ExpectedPackageManifestSha256 -ExpectedThumbprint $ExpectedThumbprint
    }

    $serviceImagePath = '"{0}" --windows-network-service' -f $serviceExe
    New-Service -Name 'OzeroNetworkBroker' -BinaryPathName $serviceImagePath `
        -StartupType Automatic -DisplayName 'Ozero Network Broker' -ErrorAction Stop | Out-Null
    $serviceCreated = $true
    $registeredService = Get-CimInstance -ClassName Win32_Service -Filter "Name='OzeroNetworkBroker'" -ErrorAction Stop
    if (-not $registeredService -or
        -not [string]::Equals([string]$registeredService.PathName, $serviceImagePath, [StringComparison]::OrdinalIgnoreCase) -or
        $registeredService.StartName -notin @('LocalSystem', 'NT AUTHORITY\SYSTEM')) {
        throw 'The newly registered service has an unexpected image path or service account.'
    }
    & sc.exe sdset OzeroNetworkBroker 'D:P(A;;GA;;;SY)(A;;GA;;;BA)(A;;0x5;;;AU)' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not restrict service control to LocalSystem and Administrators.' }
    & sc.exe description OzeroNetworkBroker 'Owns Ozero network routes, DNS leases, and WFP recovery.' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not set the Ozero service description.' }
    & sc.exe failure OzeroNetworkBroker reset= 86400 actions= restart/5000/restart/5000/restart/30000 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not configure automatic network-state recovery after a service crash.' }
    Set-OzeroServiceDataAcl -DataDirectory $dataDir
    if ($installDirectoryCreated) {
        Set-Content -LiteralPath $runtimeMarker `
            -Value 'ozero-network-service-installer-v1' -Encoding ascii
    } elseif ($msiProductCode) {
        $msiMarkerCreated = $true
        Set-Content -LiteralPath $msiMarker -Value $msiProductCode -Encoding ascii
    }
    & sc.exe start OzeroNetworkBroker | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not start Ozero network service.' }
    Wait-OzeroServiceTransition `
        -Name 'OzeroNetworkBroker' `
        -ExpectedStatus 'Running' `
        -TimeoutSeconds 60 `
        -ExpectedImagePath $serviceExe | Out-Null
} catch {
    $installFailure = $_
    if ($serviceCreated) {
        try {
            Stop-OzeroService -Name 'OzeroNetworkBroker'
        } catch {
            throw "Installation failed and the newly created service could not be stopped; package files were preserved at '$installDir'. Original error: $($installFailure.Exception.Message). Cleanup error: $($_.Exception.Message)"
        }
        & sc.exe delete OzeroNetworkBroker | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Installation failed and the newly created service could not be removed; package files were preserved at '$installDir'. Original error: $($installFailure.Exception.Message)"
        }
        $serviceAbsent = $false
        $serviceDeleteDeadline = [DateTime]::UtcNow.AddSeconds(15)
        while ([DateTime]::UtcNow -lt $serviceDeleteDeadline) {
            & sc.exe query OzeroNetworkBroker 2>$null | Out-Null
            $queryExitCode = $LASTEXITCODE
            if ($queryExitCode -eq 1060) {
                $serviceAbsent = $true
                break
            }
            if ($queryExitCode -ne 0 -and $queryExitCode -ne 1072) {
                throw "Installation failed and service deletion could not be confirmed; package files were preserved at '$installDir'. Original error: $($installFailure.Exception.Message)"
            }
            Start-Sleep -Milliseconds 250
        }
        if (-not $serviceAbsent) {
            throw "Installation failed and the newly created service remains registered; package files were preserved at '$installDir'. Original error: $($installFailure.Exception.Message)"
        }
    }
    if ($msiMarkerCreated -and (Test-Path -LiteralPath $msiMarker)) {
        Remove-Item -LiteralPath $msiMarker -Force -ErrorAction Stop
    }
    if ($installDirectoryCreated) {
        if (Test-Path -LiteralPath $runtimeMarker) {
            Remove-Item -LiteralPath $runtimeMarker -Force -ErrorAction Stop
        }
        Remove-Item -LiteralPath $installDir -Recurse -Force
    }
    throw $installFailure
}
