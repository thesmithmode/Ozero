param(
    [Parameter(Mandatory = $true)][ValidateSet('prepare', 'verify', 'client-path', 'cleanup')][string]$Mode,
    [string]$InstalledAppRoot
)
$ErrorActionPreference = 'Stop'
$bindingName = 'ozero-windows-rollback-binding.sha256'
$bindingDir = Join-Path $env:GITHUB_WORKSPACE 'desktop/build/generated/windows-warp-smoke-binding'
$resource = Join-Path $bindingDir $bindingName
$userTemp = Join-Path $env:LOCALAPPDATA 'Temp'
$blob = Join-Path $userTemp "ozero-warp-$env:GITHUB_RUN_ID-$env:GITHUB_RUN_ATTEMPT.dpapi"
if ($Mode -eq 'client-path') {
    if (-not (Test-Path -LiteralPath $blob -PathType Leaf)) { throw 'Protected WARP client identity is absent.' }
    return $blob
}
if ($Mode -eq 'cleanup') {
    foreach ($path in @($blob, $resource)) {
        if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path -ErrorAction Stop }
    }
    return
}
if ($Mode -eq 'verify') {
    $jars = @(Get-ChildItem -LiteralPath (Join-Path $InstalledAppRoot 'app') -Filter 'Ozero Desktop-*.jar' -File)
    if ($jars.Count -ne 1) { throw 'Cannot identify the installed WARP acceptance application jar.' }
    $jar = [IO.Compression.ZipFile]::OpenRead($jars[0].FullName)
    try {
        $entry = $jar.GetEntry($bindingName)
        if ($null -eq $entry -or $entry.Length -ne 64) { throw 'Installed WARP acceptance binding is absent.' }
        $reader = [IO.StreamReader]::new($entry.Open())
        try { $actual = $reader.ReadToEnd() } finally { $reader.Dispose() }
        if ($actual -cne [IO.File]::ReadAllText($resource)) { throw 'Installed WARP acceptance binding differs.' }
    } finally { $jar.Dispose() }
    return
}
if ((Test-Path -LiteralPath $resource) -or (Test-Path -LiteralPath $blob)) {
    throw 'Refusing to replace an existing WARP acceptance input.'
}
$raw = $null
$createdBlob = $false
try {
    [void][IO.Directory]::CreateDirectory($userTemp)
    [void][IO.Directory]::CreateDirectory($bindingDir)
    $generator = Join-Path $env:GITHUB_WORKSPACE 'desktop/tests/fixtures/GenerateWarpSmokeIdentity.java'
    # Capture private output; only the public commitment enters the Java resource tree.
    $rows = @(& (Join-Path $env:JAVA_HOME 'bin/java.exe') $generator $resource)
    if ($LASTEXITCODE -ne 0 -or $rows.Count -ne 2) { throw 'Could not provision WARP acceptance identity.' }
    $raw = [Text.Encoding]::ASCII.GetBytes(($rows -join "`n"))
    $protected = [Security.Cryptography.ProtectedData]::Protect(
        $raw, $null, [Security.Cryptography.DataProtectionScope]::CurrentUser
    )
    $stream = [IO.File]::Open($blob, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    $createdBlob = $true
    try { $stream.Write($protected, 0, $protected.Length) } finally { $stream.Dispose() }
} catch {
    if ($createdBlob) { Remove-Item -LiteralPath $blob -ErrorAction SilentlyContinue }
    if (Test-Path -LiteralPath $resource) { Remove-Item -LiteralPath $resource -ErrorAction SilentlyContinue }
    throw
} finally {
    if ($null -ne $raw) { [Array]::Clear($raw, 0, $raw.Length) }
    $rows = $null
}
