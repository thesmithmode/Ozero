param(
    [Parameter(Mandatory = $true)][string]$ExpectedThumbprint,
    [Parameter(Mandatory = $true)][string]$ExpectedPackageManifestSha256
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
$packageRoot = Join-Path $PSScriptRoot 'package'
Test-OzeroPackage -Root $packageRoot -ExpectedManifestSha256 $ExpectedPackageManifestSha256 -ExpectedThumbprint $ExpectedThumbprint

$installDir = Join-Path $env:ProgramFiles 'Ozero'
$serviceExe = Join-Path $installDir 'Ozero.exe'
$dataDir = Join-Path $env:ProgramData 'Ozero\NetworkService'
if (Test-Path -LiteralPath $installDir) { throw 'Ozero is already installed. Use update-network-service.ps1.' }
$existing = Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue
if ($existing) { throw 'The Ozero network service already exists without its installation directory. Preserve it and resolve it before installing.' }

$installDirectoryCreated = $false
$serviceCreated = $false
try {
    New-Item -ItemType Directory -Path $installDir | Out-Null
    $installDirectoryCreated = $true
    Get-ChildItem -LiteralPath $packageRoot -Force | Copy-Item -Destination $installDir -Recurse -Force
    Set-OzeroInstallAcl -InstallDirectory $installDir
    Test-OzeroPackage -Root $installDir -ExpectedManifestSha256 $ExpectedPackageManifestSha256 -ExpectedThumbprint $ExpectedThumbprint

    & sc.exe create OzeroNetworkBroker binPath= "`"$serviceExe`" --windows-network-service" start= auto obj= LocalSystem DisplayName= 'Ozero Network Broker' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not register the Ozero network service.' }
    $serviceCreated = $true
    & sc.exe sdset OzeroNetworkBroker 'D:P(A;;GA;;;SY)(A;;GA;;;BA)(A;;0x5;;;AU)' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not restrict service control to LocalSystem and Administrators.' }
    & sc.exe description OzeroNetworkBroker 'Owns Ozero network routes, DNS leases, and WFP recovery.' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not set the Ozero service description.' }
    & sc.exe failure OzeroNetworkBroker reset= 86400 actions= restart/5000/restart/5000/restart/30000 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not configure automatic network-state recovery after a service crash.' }
    Set-OzeroServiceDataAcl -DataDirectory $dataDir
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
    if ($installDirectoryCreated) {
        Remove-Item -LiteralPath $installDir -Recurse -Force
    }
    throw $installFailure
}
