param([Parameter(Mandatory = $true)][string]$ExpectedThumbprint, [switch]$Standalone)
$ErrorActionPreference = 'Stop'
if ($ExpectedThumbprint -notmatch '^[A-Fa-f0-9]{40,64}$') { throw 'A pinned signing certificate thumbprint is required.' }

function Assert-PinnedSignature([string]$Path) {
    $signature = Get-AuthenticodeSignature -LiteralPath $Path
    if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Thumbprint -ne $ExpectedThumbprint.ToUpperInvariant()) {
        throw "Uninstaller component signature does not match the pinned publisher: $Path"
    }
}

Assert-PinnedSignature $PSCommandPath
Assert-PinnedSignature (Join-Path $PSScriptRoot 'NetworkServicePackage.psm1')
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = [Security.Principal.WindowsPrincipal]::new($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Run service removal from an elevated administrator terminal.'
}
Import-Module (Join-Path $PSScriptRoot 'NetworkServicePackage.psm1') -Force
Assert-OzeroProtectedParent -Path $env:ProgramFiles

$service = Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue
$dataDir = Join-Path $env:ProgramData 'Ozero\NetworkService'
$dataRoot = Split-Path -Parent $dataDir
if (Test-Path -LiteralPath $dataRoot) { Assert-OzeroSafeTree -Root $dataRoot }
$runtimeMarker = Join-Path $dataDir 'installed-runtime-owner.txt'
$serviceOwnsRuntime = $false
if (Test-Path -LiteralPath $runtimeMarker -PathType Leaf) {
    $markerValue = (Get-Content -LiteralPath $runtimeMarker -TotalCount 1).Trim()
    $serviceOwnsRuntime = $markerValue -eq 'ozero-network-service-installer-v1'
}
if ($serviceOwnsRuntime -and ((Test-Path -LiteralPath (Join-Path $dataDir 'installed-msi-owner.txt')) -or
        (-not $Standalone -and (Get-OzeroMsiProductCode)))) {
    throw 'Runtime ownership conflicts with an MSI installation. Preserve the service and application; inspect Windows Apps and Features.'
}
$runtimeName = if ($Standalone) { 'OzeroServiceApp' } else { 'Ozero' }
$installDir = Join-Path $env:ProgramFiles $runtimeName
if ($Standalone) {
    foreach ($path in @(($installDir + '.update-staged'), ($installDir + '.update-backup'))) {
        if (Test-Path -LiteralPath $path) { throw "A previous update left recovery data; preserve it before uninstalling: $path" }
    }
}
if ($Standalone -and $service) {
    $snapshot = Get-OzeroServiceRuntimeSnapshot -Name 'OzeroNetworkBroker'
    $expectedImage = '"{0}" --windows-network-service' -f (Join-Path $installDir 'Ozero.exe')
    if (-not [string]::Equals($snapshot.ImagePath.Trim(), $expectedImage, [StringComparison]::OrdinalIgnoreCase) -or
        ($snapshot.State -ne 'Stopped' -and (-not $snapshot.ProcessImagePath -or
            -not [string]::Equals([IO.Path]::GetFullPath($snapshot.ProcessImagePath),
                [IO.Path]::GetFullPath((Join-Path $installDir 'Ozero.exe')), [StringComparison]::OrdinalIgnoreCase)))) {
        throw 'The network service belongs to a different runtime; preserve both installations.'
    }
}
if ($serviceOwnsRuntime -and (Test-Path -LiteralPath $installDir)) {
    Assert-OzeroSafeTree -Root $installDir
    $installedManifest = Join-Path $installDir 'package.sha256'
    if (-not (Test-Path -LiteralPath $installedManifest -PathType Leaf)) {
        throw 'Installed package manifest is missing; preserve the runtime and inspect its contents.'
    }
    $installedManifestHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $installedManifest).Hash
    Test-OzeroPackage -Root $installDir -ExpectedManifestSha256 $installedManifestHash -ExpectedThumbprint $ExpectedThumbprint
}
if ($service -and $service.Status -ne 'Stopped') {
    Stop-OzeroService -Name 'OzeroNetworkBroker'
}
foreach ($journal in @('network-lease.bin', 'dns-recovery.bin', 'warp-lease.bin')) {
    $path = Join-Path $dataDir $journal
    if (Test-Path -LiteralPath $path) {
        throw "Refusing to remove service with unrecovered network state: $path"
    }
}
$hevRuntime = Join-Path $env:ProgramData 'Ozero\HevRuntime'
if ((Test-Path -LiteralPath $hevRuntime) -and (Get-ChildItem -LiteralPath $hevRuntime -Force)) {
    throw 'Refusing to remove service with unrecovered HEV runtime state.'
}
if ($service) {
    & sc.exe delete OzeroNetworkBroker | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not remove the Ozero network service registration.' }
}
if ($serviceOwnsRuntime -and (Test-Path -LiteralPath $installDir)) {
    Remove-Item -LiteralPath $installDir -Recurse -Force
}
# Never recursively delete service data: diagnostics and other unfamiliar files
# can be valuable for recovery or belong to the user. Remove only our markers.
foreach ($marker in @($runtimeMarker, (Join-Path $dataDir 'installed-msi-owner.txt'))) {
    if (Test-Path -LiteralPath $marker -PathType Leaf) { Remove-Item -LiteralPath $marker -Force -ErrorAction Stop }
}
if ((Test-Path -LiteralPath $dataDir) -and -not @(Get-ChildItem -LiteralPath $dataDir -Force).Count) {
    Remove-Item -LiteralPath $dataDir -Force -ErrorAction Stop
}
