$ErrorActionPreference = 'Stop'
$directory = Join-Path ([System.IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
New-Item -ItemType Directory -Path $directory | Out-Null
$previousSummary = $env:GITHUB_STEP_SUMMARY
try {
    $env:GITHUB_STEP_SUMMARY = Join-Path $directory 'summary.md'
    $class = 'ru.ozero.desktop.settings.DesktopSubscriptionStoreTest'
    $report = Join-Path $directory "TEST-$class.xml"
    @'
<testsuite name="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest" tests="4" failures="1" errors="1" skipped="1">
  <testcase classname="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest" name="private" time="1"/>
  <testcase classname="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest" name="private" time="1"><failure>secret</failure></testcase>
  <testcase classname="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest" name="private" time="1"><error>secret</error></testcase>
  <testcase classname="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest" name="private" time="1"><skipped/></testcase>
</testsuite>
'@ | Set-Content -LiteralPath $report -Encoding utf8
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 2 -or $output[0] -cne 'COUNT OBSERVED_ONLY' -or $output[1] -cne 'COUNT DesktopSubscriptionStoreTest passed=1 failed=2 skipped=1') { throw 'Incorrect count output' }
    $original = Get-Content -LiteralPath $report -Raw
    $original.Replace('<testsuite name="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest"', '<testsuite name="private suite"') | Set-Content -LiteralPath $report -Encoding utf8
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Mismatched suite name was not rejected' }
    $original.Replace(' name="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest"', '') | Set-Content -LiteralPath $report -Encoding utf8
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Missing suite name was not rejected' }
    $original.Replace('classname="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest"', 'classname="foreign.Test"') | Set-Content -LiteralPath $report -Encoding utf8
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Mismatched case class was not rejected' }
    '<testsuite name="ru.ozero.desktop.settings.DesktopSubscriptionStoreTest" tests="0" failures="0" errors="0" skipped="0"/>' | Set-Content -LiteralPath (Join-Path $directory 'TEST-foreign.xml') -Encoding utf8
    Remove-Item -LiteralPath $report
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Empty suite with foreign filename was not rejected' }
    '<testsuite name="foreign.Test" tests="0" failures="0" errors="0" skipped="0"/>' | Set-Content -LiteralPath $report -Encoding utf8
    Remove-Item -LiteralPath (Join-Path $directory 'TEST-foreign.xml')
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Empty suite with foreign name was not rejected' }
    $original | Set-Content -LiteralPath $report -Encoding utf8
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory, (Join-Path $directory 'missing')) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Missing directory was not reported' }
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory))
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Unfinished test step was not reported' }
    foreach ($attribute in @('tests', 'failures', 'errors', 'skipped')) {
        $wrong = if ($attribute -eq 'tests') { '5' } else { '2' }
        $original.Replace("$attribute=`"$(if ($attribute -eq 'tests') { '4' } else { '1' })`"", "$attribute=`"$wrong`"") | Set-Content -LiteralPath $report -Encoding utf8
        $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
        if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Mismatched suite totals were not rejected' }
    }
    $original | Set-Content -LiteralPath $report -Encoding utf8
    $duplicate = Join-Path $directory 'duplicate'
    New-Item -ItemType Directory -Path $duplicate | Out-Null
    Copy-Item -LiteralPath $report -Destination $duplicate
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory, $duplicate) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Duplicate report was not rejected' }
    Copy-Item -LiteralPath $report -Destination (Join-Path $directory 'TEST-foreign.xml')
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Foreign report was not rejected' }
    '<testsuite><testcase' | Set-Content -LiteralPath (Join-Path $directory 'TEST-foreign.xml') -Encoding utf8
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Malformed report was not rejected' }
    '<!DOCTYPE testsuite [<!ENTITY x "secret">]><testsuite>&x;</testsuite>' | Set-Content -LiteralPath (Join-Path $directory 'TEST-foreign.xml') -Encoding utf8
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @($directory) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'DTD report was not rejected' }
    $output = @(& "$PSScriptRoot/junit-timings.ps1" -ResultsDirectories @((Join-Path $directory 'missing')) -ResultsComplete)
    if ($output.Count -ne 1 -or $output[0] -cne 'COUNT INCOMPLETE') { throw 'Missing reports were not reported' }
} finally {
    $env:GITHUB_STEP_SUMMARY = $previousSummary
    Remove-Item -LiteralPath $directory -Recurse -Force
}
