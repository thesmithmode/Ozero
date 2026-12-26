param(
    [Parameter(Mandatory = $true)][string]$DistributionRoot,
    [Parameter(Mandatory = $true)][string]$OutputRoot
)
$ErrorActionPreference = 'Stop'
$distribution = (Resolve-Path -LiteralPath $DistributionRoot -ErrorAction Stop).Path
if (-not (Test-Path -LiteralPath (Join-Path $distribution 'Ozero.exe') -PathType Leaf)) {
    throw 'Compose Windows distribution must contain Ozero.exe at its root.'
}
if (-not (Test-Path -LiteralPath (Join-Path $distribution 'app') -PathType Container)) {
    throw 'Compose Windows distribution is missing its app runtime tree.'
}
if (Test-Path -LiteralPath $OutputRoot) { throw 'Staging output already exists; preserve it and choose a new directory.' }
$package = Join-Path $OutputRoot 'package'
New-Item -ItemType Directory -Force -Path $package | Out-Null
Get-ChildItem -LiteralPath $distribution -Force | Copy-Item -Destination $package -Recurse -Force
& (Join-Path $PSScriptRoot 'New-PackageManifest.ps1') -PackageRoot $package
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'install-network-service.ps1') -Destination $OutputRoot
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'update-network-service.ps1') -Destination $OutputRoot
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'uninstall-network-service.ps1') -Destination $OutputRoot
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'NetworkServicePackage.psm1') -Destination $OutputRoot
foreach ($name in @('Build-ServiceBootstrapper.ps1', 'Invoke-ServiceBootstrap.ps1',
        'OzeroBootstrapper.cpp', 'OzeroBootstrapper.manifest', 'New-PackageManifest.ps1')) {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $name) -Destination $OutputRoot
}
Copy-Item -LiteralPath (Join-Path $PSScriptRoot '../../README.md') -Destination (Join-Path $OutputRoot 'README-ServicePackage.md')
$manifestHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $package 'package.sha256')).Hash.ToLowerInvariant()
Write-Output "Windows package tree staged at $OutputRoot"
Write-Output "Release metadata must publish this package manifest SHA-256 out-of-band: $manifestHash"
