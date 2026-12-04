function Test-OzeroPackage {
    param(
        [Parameter(Mandatory = $true)][string]$Root,
        [Parameter(Mandatory = $true)][string]$ExpectedManifestSha256,
        [Parameter(Mandatory = $true)][string]$ExpectedThumbprint
    )
    if ($ExpectedManifestSha256 -notmatch '^[A-Fa-f0-9]{64}$') { throw 'A release-pinned package manifest SHA-256 is required.' }
    if ($ExpectedThumbprint -notmatch '^[A-Fa-f0-9]{40,64}$') { throw 'A pinned signing certificate thumbprint is required.' }
    $resolvedRoot = (Resolve-Path -LiteralPath $Root -ErrorAction Stop).Path
    $manifestPath = Join-Path $resolvedRoot 'package.sha256'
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
    New-Item -ItemType Directory -Force -Path $DataDirectory | Out-Null
    foreach ($directory in @($dataRoot, $DataDirectory)) {
        & icacls.exe $directory /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)(F)' '*S-1-5-32-544:(OI)(CI)(F)' | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Could not secure service data directory: $directory" }
        & icacls.exe $directory /setowner '*S-1-5-18' | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Could not set service data directory owner: $directory" }
    }
}
