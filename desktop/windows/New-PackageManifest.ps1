param([Parameter(Mandatory = $true)][string]$PackageRoot)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $PackageRoot -ErrorAction Stop).Path
$manifest = Join-Path $root 'package.sha256'
$entries = [System.Collections.Generic.List[string]]::new()
foreach ($item in Get-ChildItem -LiteralPath $root -Force -Recurse) {
    if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Package contains a reparse point: $($item.FullName)" }
    if ($item.PSIsContainer -or $item.FullName -eq $manifest) { continue }
    $relative = $item.FullName.Substring($root.Length).TrimStart([char]'\', [char]'/').Replace('\', '/')
    $digest = (Get-FileHash -Algorithm SHA256 -LiteralPath $item.FullName).Hash.ToLowerInvariant()
    $entries.Add("$digest  $relative")
}
$entries.Sort([StringComparer]::Ordinal)
[IO.File]::WriteAllText($manifest, ($entries -join "`n") + "`n", [Text.UTF8Encoding]::new($false))
