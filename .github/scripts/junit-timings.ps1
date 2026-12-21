param([Parameter(Mandatory = $true)][string[]]$ResultsDirectories)

$ErrorActionPreference = 'Stop'
$classes = [System.Collections.Generic.Dictionary[string, object]]::new([StringComparer]::Ordinal)
$settings = [System.Xml.XmlReaderSettings]::new()
$settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
$settings.XmlResolver = $null

foreach ($directory in $ResultsDirectories) {
    if (-not (Test-Path -LiteralPath $directory -PathType Container)) { continue }
    foreach ($file in Get-ChildItem -LiteralPath $directory -Filter 'TEST-*.xml' -File) {
        $reader = $null
        try {
            $reader = [System.Xml.XmlReader]::Create($file.FullName, $settings)
            $document = [System.Xml.XmlDocument]::new()
            $document.XmlResolver = $null
            $document.Load($reader)
            foreach ($case in $document.SelectNodes('//testcase')) {
                $name = $case.GetAttribute('classname')
                if ($name -notmatch '^[A-Za-z0-9_.$]+$') { continue }
                $seconds = 0.0
                if (-not [double]::TryParse($case.GetAttribute('time'), [Globalization.NumberStyles]::Float,
                        [Globalization.CultureInfo]::InvariantCulture, [ref]$seconds)) { continue }
                if ($seconds -lt 0 -or [double]::IsNaN($seconds) -or [double]::IsInfinity($seconds)) { continue }
                if (-not $classes.ContainsKey($name)) {
                    $classes[$name] = [pscustomobject]@{ Class = $name; Seconds = 0.0; Count = 0 }
                }
                $classes[$name].Seconds += $seconds
                $classes[$name].Count++
            }
        } catch [System.Xml.XmlException] {
            continue
        } finally {
            if ($null -ne $reader) { $reader.Dispose() }
        }
    }
}

if ($classes.Count -gt 0) {
    $lines = @('### Slowest test classes', '', '| Class | Seconds | Tests |', '| --- | ---: | ---: |')
    $slowest = @($classes.Values | Sort-Object Seconds -Descending | Select-Object -First 10)
    foreach ($entry in $slowest) {
        $seconds = $entry.Seconds.ToString('F2', [Globalization.CultureInfo]::InvariantCulture)
        $lines += "| $($entry.Class) | $seconds | $($entry.Count) |"
    }
    $lines | Add-Content -LiteralPath $env:GITHUB_STEP_SUMMARY -Encoding utf8
}
