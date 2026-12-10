param(
    [Parameter(Mandatory = $true)]
    [string] $Directory,
    [switch] $Once
)

$ErrorActionPreference = 'Stop'

function Set-WindowsRouteObserverResponseOwner {
    param([Parameter(Mandatory = $true)][string] $Path)
    if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) { return }
    $responseAcl = Get-Acl -LiteralPath $Path
    $responseAcl.SetOwner([Security.Principal.SecurityIdentifier]::new('S-1-5-32-544'))
    Set-Acl -LiteralPath $Path -AclObject $responseAcl
}

function Invoke-WindowsRouteObserverPass {
    param([Parameter(Mandatory = $true)][string] $ObserverDirectory)
    $requestDirectory = Join-Path $ObserverDirectory 'requests'
    $responseDirectory = Join-Path $ObserverDirectory 'responses'
    foreach ($requestPath in (Get-ChildItem -LiteralPath $requestDirectory -Filter '*.request' -File -ErrorAction SilentlyContinue)) {
        $nonce = [IO.Path]::GetFileNameWithoutExtension($requestPath.Name)
        $parsedNonce = [Guid]::Empty
        if ($nonce -notmatch '^[0-9a-fA-F-]{36}$' -or -not [Guid]::TryParseExact($nonce, 'D', [ref]$parsedNonce)) {
            Remove-Item -LiteralPath $requestPath.FullName -Force
            continue
        }
        $responsePath = Join-Path $responseDirectory ($nonce + '.response')
        try {
            $requestItem = Get-Item -LiteralPath $requestPath.FullName -Force
            if (($requestItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 -or $requestItem.Length -gt 8192) { throw 'invalid request file' }
            if (Test-Path -LiteralPath $responsePath) { throw 'duplicate response' }
            $lines = [IO.File]::ReadAllLines($requestPath.FullName)
            if ($lines.Count -lt 3 -or $lines.Count -gt 66 -or $lines[0] -ne $nonce -or $lines[1] -notin @('ROUTES', 'SERVICES')) { throw 'invalid request' }
            $values = @($lines | Select-Object -Skip 2 | Where-Object { $_ })
            if ($values.Count -eq 0 -or @($values | Where-Object { $_.Length -gt 128 }).Count -ne 0) { throw 'invalid input count' }
            if ($lines[1] -eq 'ROUTES') {
                foreach ($value in $values) {
                    $parts = $value.Split('/')
                    $address = [Net.IPAddress]::None
                    if ($parts.Count -ne 2 -or -not [Net.IPAddress]::TryParse($parts[0], [ref]$address) -or $parts[1] -notmatch '^\d{1,3}$') { throw 'invalid route input' }
                    $limit = if ($address.AddressFamily -eq [Net.Sockets.AddressFamily]::InterNetwork) { 32 } else { 128 }
                    if ([int]$parts[1] -gt $limit) { throw 'invalid route input' }
                }
                $selected = @(Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop | Where-Object { $values -contains $_.DestinationPrefix } | ForEach-Object {
                    @($_.DestinationPrefix, $_.InterfaceIndex, $_.NextHop, $_.RouteMetric, $_.Protocol, $_.State) -join '|'
                } | Sort-Object)
                foreach ($row in $selected) {
                    $fields = $row.Split('|')
                    $interfaceIndex = 0
                    $metric = 0
                    if ($fields.Count -ne 6 -or $fields[0] -notin $values -or -not [int]::TryParse($fields[1], [ref]$interfaceIndex) -or $interfaceIndex -le 0 -or [string]::IsNullOrWhiteSpace($fields[2]) -or -not [int]::TryParse($fields[3], [ref]$metric) -or $metric -lt 0 -or $fields[4] -notmatch '^[A-Za-z0-9_-]+$' -or $fields[5] -notmatch '^[A-Za-z0-9_-]+$') { throw 'invalid route result' }
                }
            } else {
                if (@($values | Where-Object { $_ -notmatch '^(AmneziaWGTunnel|WireGuardTunnel)\$ozero[A-Za-z0-9]{9}$' }).Count -ne 0) { throw 'invalid service input' }
                $selected = @()
                foreach ($name in $values) {
                    & (Join-Path $env:SystemRoot 'System32/sc.exe') query $name | Out-Null
                    $serviceQueryCode = $LASTEXITCODE
                    if ($serviceQueryCode -eq 0) { $selected += $name }
                    elseif ($serviceQueryCode -ne 1060) { throw 'service query failed' }
                }
                $selected = @($selected | Sort-Object)
            }
            $responseTemp = $responsePath + '.tmp'
            [IO.File]::WriteAllLines($responseTemp, @('OK|' + $nonce) + $selected, [Text.Encoding]::ASCII)
            Set-WindowsRouteObserverResponseOwner -Path $responseTemp
            [IO.File]::Move($responseTemp, $responsePath)
        } catch {
            $responseTemp = $responsePath + '.tmp'
            [IO.File]::WriteAllLines($responseTemp, @('ERROR|' + $nonce), [Text.Encoding]::ASCII)
            Set-WindowsRouteObserverResponseOwner -Path $responseTemp
            [IO.File]::Move($responseTemp, $responsePath)
        } finally {
            Remove-Item -LiteralPath $requestPath.FullName -Force -ErrorAction SilentlyContinue
        }
    }
}

if ($Once) {
    Invoke-WindowsRouteObserverPass -ObserverDirectory $Directory
} else {
    while ($true) {
        Invoke-WindowsRouteObserverPass -ObserverDirectory $Directory
        Start-Sleep -Milliseconds 25
    }
}
