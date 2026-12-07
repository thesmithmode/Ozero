$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$usqueUrl = 'https://github.com/Diniboy1123/usque/releases/download/v4.2.1/usque_4.2.1_windows_amd64.zip'
$usqueSha256 = 'f6f7f0a1a2bc9bcc15cf563ec1f892d00690a92c086b23ed3211b802209099e7'
$wintunUrl = 'https://www.wintun.net/builds/wintun-0.14.1.zip'
$wintunSha256 = '07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51'

Add-Type -AssemblyName System.IO.Compression.FileSystem

function Copy-ArchiveEntry {
    param(
        [System.IO.Compression.ZipArchive]$Archive,
        [string]$EntryName,
        [string]$Destination
    )

    $entries = @($Archive.Entries | Where-Object { $_.FullName -ceq $EntryName })
    if ($entries.Count -ne 1) {
        throw "Expected exactly one archive entry: $EntryName"
    }

    $inputStream = $entries[0].Open()
    try {
        $outputStream = [System.IO.File]::Create($Destination)
        try {
            $inputStream.CopyTo($outputStream)
        }
        finally {
            $outputStream.Dispose()
        }
    }
    finally {
        $inputStream.Dispose()
    }
}

function Assert-ArchiveHash {
    param(
        [string]$Path,
        [string]$Expected,
        [string]$Name
    )

    $actual = (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -cne $Expected) {
        throw "SHA-256 mismatch for $Name. Expected $Expected; received $actual"
    }
}

$repoRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\..\..'))
$destinationParent = Join-Path $repoRoot 'desktop\src\main\resources\native\masque'
$destination = Join-Path $destinationParent 'windows-x86_64'
$stagingRoot = Join-Path $destinationParent ('.windows-x86_64.' + [guid]::NewGuid().ToString('N'))
$stagedOutput = Join-Path $stagingRoot 'new'
$previousOutput = Join-Path $stagingRoot 'previous'
$assetDownloader = Join-Path $PSScriptRoot 'download_asset.py'
$readyHookSource = Join-Path $PSScriptRoot 'ready-hook\main.go'

New-Item -ItemType Directory -Path $destinationParent -Force | Out-Null

try {
    New-Item -ItemType Directory -Path $stagedOutput -Force | Out-Null
    $usqueArchive = Join-Path $stagingRoot 'usque.zip'
    $wintunArchive = Join-Path $stagingRoot 'wintun.zip'
    & python $assetDownloader --url $usqueUrl --output $usqueArchive --sha256 $usqueSha256
    if ($LASTEXITCODE -ne 0) { throw 'Could not download and verify the pinned usque Windows archive.' }
    & python $assetDownloader --url $wintunUrl --output $wintunArchive --sha256 $wintunSha256
    if ($LASTEXITCODE -ne 0) { throw 'Could not download and verify the pinned Wintun Windows archive.' }
    Assert-ArchiveHash -Path $usqueArchive -Expected $usqueSha256 -Name 'usque v4.2.1'
    Assert-ArchiveHash -Path $wintunArchive -Expected $wintunSha256 -Name 'Wintun 0.14.1'
    if (-not (Get-Command go -ErrorAction SilentlyContinue)) {
        throw 'Go is required to build the MASQUE readiness hook.'
    }

    $usqueZip = [System.IO.Compression.ZipFile]::OpenRead($usqueArchive)
    try {
        Copy-ArchiveEntry -Archive $usqueZip -EntryName 'usque.exe' -Destination (Join-Path $stagedOutput 'usque.exe')
        Copy-ArchiveEntry -Archive $usqueZip -EntryName 'LICENSE.md' -Destination (Join-Path $stagedOutput 'LICENSE.md')
    }
    finally {
        $usqueZip.Dispose()
    }

    $previousGo111Module = $env:GO111MODULE
    $previousCgoEnabled = $env:CGO_ENABLED
    $env:GO111MODULE = 'off'
    $env:CGO_ENABLED = '0'
    try {
        & go build -trimpath -buildvcs=false -o (Join-Path $stagedOutput 'ozero-masque-ready.exe') $readyHookSource
        if ($LASTEXITCODE -ne 0) { throw 'Could not build the MASQUE readiness hook.' }
    }
    finally {
        if ($null -eq $previousGo111Module) { Remove-Item Env:GO111MODULE -ErrorAction SilentlyContinue }
        else { $env:GO111MODULE = $previousGo111Module }
        if ($null -eq $previousCgoEnabled) { Remove-Item Env:CGO_ENABLED -ErrorAction SilentlyContinue }
        else { $env:CGO_ENABLED = $previousCgoEnabled }
    }

    $wintunZip = [System.IO.Compression.ZipFile]::OpenRead($wintunArchive)
    try {
        Copy-ArchiveEntry -Archive $wintunZip -EntryName 'wintun/bin/amd64/wintun.dll' -Destination (Join-Path $stagedOutput 'wintun.dll')
        Copy-ArchiveEntry -Archive $wintunZip -EntryName 'wintun/LICENSE.txt' -Destination (Join-Path $stagedOutput 'wintun-LICENSE.txt')
    }
    finally {
        $wintunZip.Dispose()
    }

    if (Test-Path -LiteralPath $destination) {
        if (-not (Test-Path -LiteralPath $destination -PathType Container)) {
            throw "The runtime destination exists and is not a directory: $destination"
        }
        [System.IO.Directory]::Move($destination, $previousOutput)
    }
    [System.IO.Directory]::Move($stagedOutput, $destination)
}
finally {
    if ((Test-Path -LiteralPath $previousOutput -PathType Container) -and -not (Test-Path -LiteralPath $destination)) {
        [System.IO.Directory]::Move($previousOutput, $destination)
    }
    if (Test-Path -LiteralPath $stagingRoot) {
        Remove-Item -LiteralPath $stagingRoot -Recurse -Force
    }
}
