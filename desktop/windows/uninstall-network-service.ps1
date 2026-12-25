param([Parameter(Mandatory = $true)][string]$ExpectedThumbprint)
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

$service = Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue
$dataDir = Join-Path $env:ProgramData 'Ozero\NetworkService'
$runtimeMarker = Join-Path $dataDir 'installed-runtime-owner.txt'
$serviceOwnsRuntime = $false
if (Test-Path -LiteralPath $runtimeMarker -PathType Leaf) {
    $markerValue = (Get-Content -LiteralPath $runtimeMarker -TotalCount 1).Trim()
    $serviceOwnsRuntime = $markerValue -eq 'ozero-network-service-installer-v1'
}
if ($serviceOwnsRuntime -and ((Test-Path -LiteralPath (Join-Path $dataDir 'installed-msi-owner.txt')) -or (Get-OzeroMsiProductCode))) {
    throw 'Runtime ownership conflicts with an MSI installation. Preserve the service and application; inspect Windows Apps and Features.'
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
$installDir = Join-Path $env:ProgramFiles 'Ozero'
if ($serviceOwnsRuntime -and (Test-Path -LiteralPath $installDir)) {
    Remove-Item -LiteralPath $installDir -Recurse -Force
}
if (Test-Path -LiteralPath $dataDir) { Remove-Item -LiteralPath $dataDir -Recurse -Force }
