param(
    [Parameter(Mandatory = $true)][string]$ExpectedThumbprint,
    [Parameter(Mandatory = $true)][string]$ExpectedPackageManifestSha256,
    [switch]$KeepBackup,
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

$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = [Security.Principal.WindowsPrincipal]::new($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Run service updates from an elevated administrator terminal.'
}
if ($ExpectedThumbprint -notmatch '^[A-Fa-f0-9]{40,64}$') { throw 'A pinned signing certificate thumbprint is required.' }
Assert-OzeroProtectedParent -Path $env:ProgramFiles
$packageRoot = Join-Path $PSScriptRoot 'package'
Test-OzeroPackage -Root $packageRoot -ExpectedManifestSha256 $ExpectedPackageManifestSha256 -ExpectedThumbprint $ExpectedThumbprint
$runtimeName = if ($Standalone) { 'OzeroServiceApp' } else { 'Ozero' }
$target = Join-Path $env:ProgramFiles $runtimeName
if (-not (Test-Path -LiteralPath (Join-Path $target 'Ozero.exe') -PathType Leaf)) {
    throw 'The installed Ozero service runtime is missing.'
}
Assert-OzeroSafeTree -Root $target
$dataRoot = Join-Path $env:ProgramData 'Ozero'
if (Test-Path -LiteralPath $dataRoot) { Assert-OzeroSafeTree -Root $dataRoot }
# Directory swaps must never replace an MSI-owned application image.
$msiMarker = Join-Path $env:ProgramData 'Ozero\NetworkService\installed-msi-owner.txt'
if (Test-Path -LiteralPath $msiMarker) {
    throw 'The installed runtime is MSI-managed. Preserve it and use Windows Apps and Features or its original installer to update it.'
}
if (Get-OzeroMsiProductCode) {
    throw 'An Ozero MSI registration exists. Preserve the installation and use its original installer to update it.'
}
# Legacy standalone packages include this manifest. An unmarked tree without it
# has ambiguous ownership and must not be moved or removed by the updater.
if (-not (Test-Path -LiteralPath (Join-Path $target 'package.sha256') -PathType Leaf)) {
    throw 'Runtime ownership is ambiguous. Preserve it and inspect the Ozero service and Windows Apps and Features.'
}
$installedSignature = Get-AuthenticodeSignature -LiteralPath (Join-Path $target 'Ozero.exe')
if ($installedSignature.Status -ne 'Valid') {
    throw 'The installed launcher signature cannot be validated. Preserve it and inspect the original service package.'
}
# The old tree will eventually be removed as the rollback backup. Refuse the
# update before stopping the service if it contains files outside its manifest
# or changed files; ownership of the directory does not imply ownership of an
# unknown file placed inside it.
$installedManifestHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $target 'package.sha256')).Hash
Test-OzeroPackage -Root $target -ExpectedManifestSha256 $installedManifestHash `
    -ExpectedThumbprint $installedSignature.SignerCertificate.Thumbprint
$runtime = Get-OzeroServiceRuntimeSnapshot -Name 'OzeroNetworkBroker'
$expectedCommand = '"{0}" --windows-network-service' -f (Join-Path $target 'Ozero.exe')
if (-not [string]::Equals($expectedCommand, $runtime.ImagePath.Trim(), [StringComparison]::OrdinalIgnoreCase)) {
    throw 'The Ozero service uses a different runtime. Preserve both installations and inspect its service configuration.'
}
if ($runtime.State -ne 'Stopped' -and (-not $runtime.ProcessId -or -not $runtime.ProcessImagePath)) {
    throw 'The active Ozero service process could not be identified. Preserve the installation and inspect the service configuration.'
}
if ($runtime.ProcessImagePath -and -not [string]::Equals(
    [IO.Path]::GetFullPath($runtime.ProcessImagePath),
    [IO.Path]::GetFullPath((Join-Path $target 'Ozero.exe')),
    [StringComparison]::OrdinalIgnoreCase
)) {
    throw 'The Ozero service process uses a different runtime. Preserve both installations and inspect its service configuration.'
}
$staged = Join-Path $env:ProgramFiles ($runtimeName + '.update-staged')
$backup = Join-Path $env:ProgramFiles ($runtimeName + '.update-backup')
if (Test-Path -LiteralPath $backup) {
    throw 'A previous service update backup exists; resolve it before retrying.'
}
if (Test-Path -LiteralPath $staged) {
    throw 'A previous service update staging directory exists; preserve it and inspect the previous update before retrying.'
}
New-Item -ItemType Directory -Path $staged -ErrorAction Stop | Out-Null
$stagedRoot = Get-Item -LiteralPath $staged -Force -ErrorAction Stop
if (($stagedRoot.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
    throw 'The service update staging directory is a reparse point; preserve it and inspect the installation.'
}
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
if (-not $KeepBackup) { Remove-Item -LiteralPath $backup -Recurse -Force }
