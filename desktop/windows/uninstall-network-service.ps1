param([Parameter(Mandatory = $true)][string]$ExpectedThumbprint)
$ErrorActionPreference = 'Stop'
if ($ExpectedThumbprint -notmatch '^[A-Fa-f0-9]{40,64}$') { throw 'A pinned signing certificate thumbprint is required.' }
$signature = Get-AuthenticodeSignature -LiteralPath $PSCommandPath
if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Thumbprint -ne $ExpectedThumbprint.ToUpperInvariant()) {
    throw 'Uninstaller signature does not match the pinned publisher certificate.'
}
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = [Security.Principal.WindowsPrincipal]::new($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Run service removal from an elevated administrator terminal.'
}
$service = Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue
if ($service -and $service.Status -ne 'Stopped') {
    Stop-Service -Name 'OzeroNetworkBroker' -Force
    (Get-Service -Name 'OzeroNetworkBroker').WaitForStatus('Stopped', [TimeSpan]::FromSeconds(60))
}
$dataDir = Join-Path $env:ProgramData 'Ozero\NetworkService'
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
if (Test-Path -LiteralPath $installDir) { Remove-Item -LiteralPath $installDir -Recurse -Force }
if (Test-Path -LiteralPath $dataDir) { Remove-Item -LiteralPath $dataDir -Recurse -Force }
