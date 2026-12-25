param(
    [Parameter(Mandatory = $true)][string]$PackageRoot,
    [Parameter(Mandatory = $true)][string]$PublisherThumbprint,
    [string]$TimestampServer,
    [switch]$Install
)
$ErrorActionPreference = 'Stop'
# Native setup and PowerShell module discovery must not leak process environment
# changes to a caller that builds several packages in the same session.
$callerEnvironment = [Environment]::GetEnvironmentVariables('Process')
try {
if ($PublisherThumbprint -notmatch '^[A-Fa-f0-9]{40}$') { throw 'A publisher certificate thumbprint is required.' }
$PublisherThumbprint = $PublisherThumbprint.ToUpperInvariant()
$rootItem = Get-Item -LiteralPath $PackageRoot -Force -ErrorAction Stop
if (-not $rootItem.PSIsContainer -or ($rootItem.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    throw 'The staging root must be a real directory.'
}
$root = $rootItem.FullName
$bootstrapper = Join-Path $root 'Ozero-Service-Setup.exe'
$bootstrapScript = Join-Path $root 'Invoke-ServiceBootstrap.ps1'
if (Test-Path -LiteralPath $bootstrapper) { throw 'Bootstrapper output exists; preserve it and use a fresh staging directory.' }
$certificates = @(
    Get-ChildItem -Path Cert:\CurrentUser\My, Cert:\LocalMachine\My -ErrorAction Stop |
        Where-Object { $_.Thumbprint -eq $PublisherThumbprint -and $_.HasPrivateKey }
)
if ($certificates.Count -ne 1) { throw 'Exactly one matching signing certificate with a private key is required.' }
$certificate = $certificates[0]
$files = @(
    (Join-Path $root 'package\Ozero.exe'),
    (Join-Path $root 'install-network-service.ps1'),
    (Join-Path $root 'update-network-service.ps1'),
    (Join-Path $root 'uninstall-network-service.ps1'),
    (Join-Path $root 'NetworkServicePackage.psm1'),
    $bootstrapScript
)
foreach ($file in $files) {
    $item = Get-Item -LiteralPath $file -Force -ErrorAction Stop
    if ($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw "Invalid signing input: $file" }
    if ($item.IsReadOnly) { $item.IsReadOnly = $false }
}
function Sign-Component([string]$Path) {
    $parameters = @{ FilePath = $Path; Certificate = $certificate; HashAlgorithm = 'SHA256' }
    if ($TimestampServer) { $parameters.TimestampServer = $TimestampServer }
    $result = Set-AuthenticodeSignature @parameters
    if ($result.Status -ne 'Valid' -or $result.SignerCertificate.Thumbprint -ne $PublisherThumbprint) {
        throw "Signing or publisher verification failed: $Path"
    }
}
foreach ($file in $files) { Sign-Component $file }
& (Join-Path $PSScriptRoot 'New-PackageManifest.ps1') -PackageRoot (Join-Path $root 'package')
$manifest = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $root 'package\package.sha256')).Hash
$scriptHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $bootstrapScript).Hash
$installHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $root 'install-network-service.ps1')).Hash
$updateHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $root 'update-network-service.ps1')).Hash
$uninstallHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $root 'uninstall-network-service.ps1')).Hash
$moduleHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $root 'NetworkServicePackage.psm1')).Hash
foreach ($hash in @($manifest, $scriptHash, $installHash, $updateHash, $uninstallHash, $moduleHash)) {
    if ($hash -notmatch '^[A-F0-9]{64}$') { throw 'Could not pin release hashes.' }
}
# Discover the installed Microsoft toolchain; never download code or tools.
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
if (-not (Test-Path -LiteralPath $vswhere -PathType Leaf)) { throw 'Microsoft C++ toolchain discovery is unavailable.' }
$vs = @(& $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath)
if ($LASTEXITCODE -ne 0 -or $vs.Count -ne 1) { throw 'A unique Microsoft C++ toolchain is required.' }
$vcvars = Join-Path $vs[0] 'VC\Auxiliary\Build\vcvars64.bat'
if (-not (Test-Path -LiteralPath $vcvars -PathType Leaf)) { throw 'Microsoft C++ x64 environment is unavailable.' }
$cmd = Join-Path ([Environment]::GetFolderPath([Environment+SpecialFolder]::System)) 'cmd.exe'
$setupCommand = 'call "' + $vcvars + '" >nul && set'
$lines = @(& $cmd /d /s /c $setupCommand)
if ($LASTEXITCODE -ne 0) { throw 'Could not initialize the Microsoft C++ environment.' }
# vcvars is loaded only for this invocation. Record every value we change,
# including variables that did not previously exist, and restore it on all exits.
$originalEnvironment = @{}
$environmentBeforeVcvars = [Environment]::GetEnvironmentVariables('Process')
try {
    foreach ($line in $lines) {
        if ($line -match '^([^=]+)=(.*)$') {
            $name = $Matches[1]
            $value = $Matches[2]
            $present = $environmentBeforeVcvars.Contains($name)
            $previous = if ($present) { $environmentBeforeVcvars[$name] } else { $null }
            if (-not $present -or $previous -cne $value) {
                if (-not $originalEnvironment.ContainsKey($name)) {
                    $originalEnvironment[$name] = @{ Present = $present; Value = $previous }
                }
                [Environment]::SetEnvironmentVariable($name, $value, 'Process')
            }
        }
    }
    $compiler = (Get-Command cl.exe -CommandType Application -ErrorAction Stop).Source
    $build = Join-Path $root ('Ozero-build-' + [Guid]::NewGuid().ToString('N'))
    if (Test-Path -LiteralPath $build) { throw 'Bootstrapper build directory already exists.' }
    New-Item -ItemType Directory -Path $build -ErrorAction Stop | Out-Null
    $pinSource = @"
#pragma once
#define OZERO_PUBLISHER L"$PublisherThumbprint"
#define OZERO_MANIFEST_HASH L"$manifest"
#define OZERO_SCRIPT_HASH L"$scriptHash"
#define OZERO_INSTALL_HASH L"$installHash"
#define OZERO_UPDATE_HASH L"$updateHash"
#define OZERO_UNINSTALL_HASH L"$uninstallHash"
#define OZERO_MODULE_HASH L"$moduleHash"
"@
    [IO.File]::WriteAllText((Join-Path $build 'OzeroReleasePins.h'), $pinSource, [Text.UTF8Encoding]::new($false))
    try {
        & $compiler /nologo /EHsc /std:c++17 /O2 /MT /D_WIN32_WINNT=0x0A00 "/I$build" "/Fe$bootstrapper" "/Fo$(Join-Path $build 'bootstrap.obj')" `
            (Join-Path $PSScriptRoot 'OzeroBootstrapper.cpp') /link /DEPENDENTLOADFLAG:0x800 /MANIFEST:EMBED /MANIFESTUAC:NO `
            "/MANIFESTINPUT:$(Join-Path $PSScriptRoot 'OzeroBootstrapper.manifest')" /SUBSYSTEM:CONSOLE
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $bootstrapper -PathType Leaf)) { throw 'Native bootstrapper compilation failed.' }
        Sign-Component $bootstrapper
        $verifiedBootstrapper = Get-AuthenticodeSignature -LiteralPath $bootstrapper
        if ($verifiedBootstrapper.Status -ne 'Valid' -or
            $verifiedBootstrapper.SignerCertificate.Thumbprint -ne $PublisherThumbprint) {
            throw 'The generated service setup did not pass publisher signature verification.'
        }
    } catch {
        if (Test-Path -LiteralPath $bootstrapper) { Remove-Item -LiteralPath $bootstrapper -Force -ErrorAction Stop }
        throw
    } finally {
        Remove-Item -LiteralPath $build -Recurse -Force -ErrorAction Stop
    }
} finally {
    foreach ($name in $originalEnvironment.Keys) {
        $previous = $originalEnvironment[$name]
        if ($previous.Present) {
            [Environment]::SetEnvironmentVariable($name, $previous.Value, 'Process')
        } else {
            Remove-Item -LiteralPath ("Env:" + $name) -ErrorAction SilentlyContinue
        }
    }
}
Write-Output "Signed bootstrapper: $bootstrapper"
Write-Output "Pinned package manifest SHA-256: $manifest"
if ($Install) {
    $installProcess = Start-Process -FilePath $bootstrapper -ArgumentList '--install' `
        -Verb RunAs -Wait -PassThru
    if ($installProcess.ExitCode -ne 0) {
        throw "Signed service setup returned exit code $($installProcess.ExitCode)."
    }
    Write-Output 'Signed service setup installation completed.'
}

} finally {
    # Restore all process variables, including any initialized by PowerShell modules.
    # Removal is distinct from restoring an existing empty string.
    $currentEnvironment = [Environment]::GetEnvironmentVariables('Process')
    $environmentRestoreError = $null
    foreach ($name in $currentEnvironment.Keys) {
        if (-not $callerEnvironment.Contains($name)) {
            try { Remove-Item -LiteralPath ("Env:" + $name) -ErrorAction Stop }
            catch { if (-not $environmentRestoreError) { $environmentRestoreError = $_ } }
        }
    }
    foreach ($name in $callerEnvironment.Keys) {
        if (-not $currentEnvironment.Contains($name) -or $currentEnvironment[$name] -cne $callerEnvironment[$name]) {
            try { [Environment]::SetEnvironmentVariable($name, $callerEnvironment[$name], 'Process') }
            catch { if (-not $environmentRestoreError) { $environmentRestoreError = $_ } }
        }
    }
    if ($environmentRestoreError) { throw 'Could not restore the bootstrapper caller environment.' }
}
