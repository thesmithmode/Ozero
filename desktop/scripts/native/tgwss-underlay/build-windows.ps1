$ErrorActionPreference = 'Stop'
$repositoryRoot = Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')
$source = Join-Path $repositoryRoot 'desktop\windows\tgwss-underlay\main_windows.go'
$destination = Join-Path $repositoryRoot 'desktop\src\main\resources\native\tgwss-underlay\windows-x86_64'
$helper = Join-Path $destination 'ozero-tgwss-underlay.exe'
$manifest = Join-Path $destination 'source-manifest.json'
$expectedGoVersion = 'go1.25.14'
$versionOutput = (& go version 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $versionOutput -notmatch "^go version $expectedGoVersion windows/amd64$") {
    throw "TGWSS helper requires the pinned Go toolchain $expectedGoVersion windows/amd64."
}
New-Item -ItemType Directory -Force $destination | Out-Null
$env:GOOS = 'windows'
$env:GOARCH = 'amd64'
$env:CGO_ENABLED = '0'
& go build -trimpath -buildvcs=false -ldflags '-s -w -buildid=' -o $helper $source
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $helper -PathType Leaf)) {
    throw 'Windows TGWSS helper build failed.'
}
$binarySha256 = (Get-FileHash -Algorithm SHA256 -LiteralPath $helper).Hash.ToLowerInvariant()
$sourceSha256 = (Get-FileHash -Algorithm SHA256 -LiteralPath $source).Hash.ToLowerInvariant()
$metadata = [ordered]@{
    version = 1
    toolchain = $expectedGoVersion
    sourceSha256 = $sourceSha256
    binarySha256 = $binarySha256
}
$metadata | ConvertTo-Json -Compress | Set-Content -LiteralPath $manifest -Encoding utf8NoBOM
