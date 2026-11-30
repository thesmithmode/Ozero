$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$scriptDirectory = Split-Path -Parent $MyInvocation.MyCommand.Path
$repositoryRoot = (Resolve-Path (Join-Path $scriptDirectory '..\..\..\..')).Path
$destination = Join-Path $repositoryRoot 'desktop\src\main\resources\native\warp\windows-x86_64'
$work = Join-Path $env:RUNNER_TEMP ('ozero-warp-windows-' + [guid]::NewGuid().ToString('N'))
$sourceCommit = '800416d673d83ed90ede02ca2ccd3683fe107d12'
$wintunUrl = 'https://www.wintun.net/builds/wintun-0.14.1.zip'
$wintunArchiveHash = '07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51'

try {
    New-Item -ItemType Directory -Force -Path $work | Out-Null
    git -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=300 clone --quiet https://github.com/amnezia-vpn/amneziawg-windows-client.git (Join-Path $work 'source')
    git -C (Join-Path $work 'source') checkout --quiet --detach $sourceCommit
    $actualCommit = (git -C (Join-Path $work 'source') rev-parse HEAD).Trim()
    if ($actualCommit -cne $sourceCommit) { throw 'Unexpected AmneziaWG Windows source revision.' }

    $buildScript = Join-Path $work 'source\build.bat'
    $buildScriptText = [IO.File]::ReadAllText($buildScript)
    $downloadMarker = 'curl -#fLo %1 %2 || exit /b 1'
    if ([regex]::Matches($buildScriptText, [regex]::Escape($downloadMarker)).Count -ne 1) {
        throw 'Pinned AmneziaWG build download marker changed.'
    }
    $retryDownload = 'curl --retry 5 --retry-all-errors --retry-delay 2 --connect-timeout 20 --max-time 300 -#fLo %1 %2 || exit /b 1'
    $buildScriptText = $buildScriptText.Replace($downloadMarker, $retryDownload)
    [IO.File]::WriteAllText($buildScript, $buildScriptText, [System.Text.UTF8Encoding]::new($false))
    $buildScriptSha256 = (Get-FileHash -Algorithm SHA256 -LiteralPath $buildScript).Hash.ToLowerInvariant()

    Push-Location (Join-Path $work 'source')
    try {
        & cmd.exe /d /c 'build.bat'
        if ($LASTEXITCODE -ne 0) { throw 'The pinned official AmneziaWG Windows build failed.' }
    }
    finally { Pop-Location }

    $binary = Join-Path $work 'source\amd64\amneziawg.exe'
    $wintun = Join-Path $work 'source\amd64\wintun.dll'
    if (-not (Test-Path -LiteralPath $binary -PathType Leaf)) { throw 'Missing x64 AmneziaWG Windows executable.' }
    if (-not (Test-Path -LiteralPath $wintun -PathType Leaf)) { throw 'Missing x64 Wintun runtime.' }

    $staged = Join-Path $work 'staged'
    New-Item -ItemType Directory -Force -Path $staged | Out-Null
    Copy-Item -LiteralPath $binary -Destination (Join-Path $staged 'amneziawg.exe')
    Copy-Item -LiteralPath $wintun -Destination (Join-Path $staged 'wintun.dll')
    Copy-Item -LiteralPath (Join-Path $work 'source\COPYING') -Destination (Join-Path $staged 'AMNEZIAWG-WINDOWS-LICENSE.txt')
    $goRoot = (& go env GOROOT).Trim()
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath (Join-Path $goRoot 'LICENSE') -PathType Leaf)) {
        throw 'The Go toolchain license notice is unavailable.'
    }
    $goVersion = (& go env GOVERSION).Trim()
    if ($LASTEXITCODE -ne 0 -or $goVersion -cne 'go1.25.14') {
        throw 'The pinned AmneziaWG Windows Go toolchain is not active.'
    }
    Copy-Item -LiteralPath (Join-Path $goRoot 'LICENSE') -Destination (Join-Path $staged 'GO-LICENSE.txt')
    $wintunArchive = Join-Path $work 'wintun-0.14.1.zip'
    Invoke-WebRequest -Uri $wintunUrl -OutFile $wintunArchive -TimeoutSec 300
    $actualWintunArchiveHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $wintunArchive).Hash.ToLowerInvariant()
    if ($actualWintunArchiveHash -cne $wintunArchiveHash) { throw 'Wintun 0.14.1 archive SHA-256 mismatch.' }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $wintunZip = [System.IO.Compression.ZipFile]::OpenRead($wintunArchive)
    try {
        $licenseEntries = @($wintunZip.Entries | Where-Object { $_.FullName -ceq 'wintun/LICENSE.txt' })
        if ($licenseEntries.Count -ne 1) { throw 'Pinned Wintun archive does not contain exactly one license notice.' }
        $licenseStream = $licenseEntries[0].Open()
        try {
            $licenseFile = [System.IO.File]::Create((Join-Path $staged 'WINTUN-LICENSE.txt'))
            try { $licenseStream.CopyTo($licenseFile) } finally { $licenseFile.Dispose() }
        }
        finally { $licenseStream.Dispose() }
    }
    finally { $wintunZip.Dispose() }
    $exeHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $binary).Hash.ToLowerInvariant()
    $wintunHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $wintun).Hash.ToLowerInvariant()
    @{
        runtime = 'AmneziaWG'
        target = 'windows-x86_64'
        source_repository = 'https://github.com/amnezia-vpn/amneziawg-windows-client'
        source_commit = $sourceCommit
        patched_build_script_sha256 = $buildScriptSha256
        go_version = $goVersion
        amneziawg_exe_sha256 = $exeHash
        wintun_dll_sha256 = $wintunHash
        wintun_version = '0.14.1'
        wintun_archive_sha256 = $wintunArchiveHash
    } | ConvertTo-Json -Depth 4 | Set-Content -Encoding utf8 (Join-Path $staged 'source-manifest.json')

    if (Test-Path -LiteralPath $destination) {
        if ((Get-Item -Force -LiteralPath $destination).Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw 'Refusing to replace a symlinked AmneziaWG runtime directory.'
        }
        Remove-Item -Recurse -Force -LiteralPath $destination
    }
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $destination) | Out-Null
    Move-Item -LiteralPath $staged -Destination $destination
    Write-Host "Staged official AmneziaWG Windows runtime from $sourceCommit."
}
finally {
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue -LiteralPath $work
}
