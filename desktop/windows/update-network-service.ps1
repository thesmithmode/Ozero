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

$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = [Security.Principal.WindowsPrincipal]::new($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Run service updates from an elevated administrator terminal.'
}
if ($ExpectedThumbprint -notmatch '^[A-Fa-f0-9]{40,64}$') { throw 'A pinned signing certificate thumbprint is required.' }
$packageRoot = Join-Path $PSScriptRoot 'package'
Test-OzeroPackage -Root $packageRoot -ExpectedManifestSha256 $ExpectedPackageManifestSha256 -ExpectedThumbprint $ExpectedThumbprint
$target = Join-Path $env:ProgramFiles 'Ozero'
if (-not (Test-Path -LiteralPath (Join-Path $target 'Ozero.exe') -PathType Leaf)) {
    throw 'The installed Ozero service runtime is missing.'
}
$staged = Join-Path $env:ProgramFiles 'Ozero.update-staged'
$backup = Join-Path $env:ProgramFiles 'Ozero.update-backup'
if (Test-Path -LiteralPath $backup) {
    throw 'A previous service update backup exists; resolve it before retrying.'
}
if (Test-Path -LiteralPath $staged) { Remove-Item -LiteralPath $staged -Recurse -Force }
New-Item -ItemType Directory -Force -Path $staged | Out-Null
$targetMoved = $false
$serviceStopped = $false
try {
    Get-ChildItem -LiteralPath $packageRoot -Force | Copy-Item -Destination $staged -Recurse -Force
    Set-OzeroInstallAcl -InstallDirectory $staged
    Test-OzeroPackage -Root $staged -ExpectedManifestSha256 $ExpectedPackageManifestSha256 -ExpectedThumbprint $ExpectedThumbprint
    Set-OzeroServiceDataAcl -DataDirectory (Join-Path $env:ProgramData 'Ozero\NetworkService')
    $service = Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop
    if ($service.Status -ne 'Stopped') {
        Stop-OzeroService -Name 'OzeroNetworkBroker'
        $serviceStopped = $true
    }
    Move-Item -LiteralPath $target -Destination $backup
    $targetMoved = $true
    Move-Item -LiteralPath $staged -Destination $target
    & sc.exe sdset OzeroNetworkBroker 'D:P(A;;GA;;;SY)(A;;GA;;;BA)(A;;0x5;;;AU)' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not restrict service control to LocalSystem and Administrators.' }
    & sc.exe failure OzeroNetworkBroker reset= 86400 actions= restart/5000/restart/5000/restart/30000 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not configure automatic network-state recovery after a service crash.' }
    Start-Service -Name 'OzeroNetworkBroker'
    Wait-OzeroServiceTransition `
        -Name 'OzeroNetworkBroker' `
        -ExpectedStatus 'Running' `
        -TimeoutSeconds 60 `
        -ExpectedImagePath (Join-Path $target 'Ozero.exe') | Out-Null
} catch {
    if ($targetMoved) {
        Stop-OzeroService -Name 'OzeroNetworkBroker'
        if (Test-Path -LiteralPath $target) { Remove-Item -LiteralPath $target -Recurse -Force }
        Move-Item -LiteralPath $backup -Destination $target
    }
    if ($serviceStopped) { Start-Service -Name 'OzeroNetworkBroker' }
    throw
} finally {
    Remove-Item -LiteralPath $staged -Recurse -Force -ErrorAction SilentlyContinue
}
# A cleanup failure must never roll back a running, verified installation.
Remove-Item -LiteralPath $backup -Recurse -Force
