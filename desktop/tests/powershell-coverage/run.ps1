#requires -Version 7.4
param([Parameter(Mandatory)][string]$Report)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/instrument.ps1"
. "$PSScriptRoot/fixtures.ps1"
$global:ozCoverage = @{}
$sandbox = [IO.Directory]::CreateTempSubdirectory().FullName
$hash = 'A' * 64
$pin = 'B' * 40
$install = Join-Path $sandbox 'install-network-service.ps1'
$update = Join-Path $sandbox 'update-network-service.ps1'
$remove = Join-Path $sandbox 'uninstall-network-service.ps1'
$module = Join-Path $sandbox 'NetworkServicePackage.psm1'
try {
    foreach ($file in $install,$update,$remove,$module) {
        $path = Join-Path "$PSScriptRoot/../../windows" (Split-Path $file -Leaf)
        $source = Convert-TestSource $path
        if ($file -eq $module) {
            # Count actual module executions, including imports that leave no commands in caller scope.
            $source = '$global:ozFake.imports++' + "`n" + $source
        }
        [IO.File]::WriteAllText($file, $source)
    }
    . "$PSScriptRoot/cases.ps1"
    $files = foreach ($name in $global:ozCoverage.Keys | Sort-Object) {
        $data = $global:ozCoverage[$name]
        foreach ($map in $data.lines,$data.branches) {
            foreach ($key in @($map.Keys)) { $map[$key] = $map[$key] -gt 0 }
        }
        @{ path = "desktop/windows/$name"; lines = $data.lines; branches = $data.branches }
    }
    @{files = @($files)} | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $Report -Encoding utf8NoBOM
} finally {
    Remove-Module NetworkServicePackage -ErrorAction SilentlyContinue
    [IO.Directory]::Delete($sandbox, $true)
}
