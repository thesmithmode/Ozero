function Get-SafeSmokeStages {
    param([Parameter(Mandatory = $true)][string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return 'no stage marker' }
    try {
        $lines = @(Get-Content -LiteralPath $Path -ErrorAction Stop)
    } catch {
        return 'stage summary unavailable'
    }
    $safeStages = [System.Collections.Generic.List[string]]::new()
    foreach ($line in $lines) {
        switch -Regex ($line) {
            '^main-entered$' { $safeStages.Add('main-entered'); continue }
            '^health-rpc-entered(?: request=[0-9a-fA-F-]{36} clientPid=[0-9]+)?$' {
                $safeStages.Add('health-rpc-entered')
                continue
            }
            '^health-rpc-returned(?: request=[0-9a-fA-F-]{36} clientPid=[0-9]+)?$' {
                $safeStages.Add('health-rpc-returned')
                continue
            }
            '^request=[0-9a-fA-F-]{36} clientPid=[0-9]+ client:(?<stage>[A-Za-z0-9-]+)(?: [A-Za-z0-9]+=(?:true|false|[0-9]+))*$' {
                if ($Matches.stage -in @(
                    'active-lease-health-entered', 'active-lease-health-returned',
                    'pipe-open-entered', 'pipe-open-returned', 'health-check-failed',
                    'pipe-close-entered', 'pipe-closed', 'request-write-entered',
                    'request-write-complete', 'response-read-entered', 'response-decoded',
                    'response-correlated', 'wait-pipe-entered', 'wait-pipe-returned',
                    'create-pipe-handle-entered', 'create-pipe-handle-returned',
                    'service-identity-check-entered', 'service-identity-verified',
                    'service-identity-pid', 'service-identity-process',
                    'service-identity-image-query', 'service-identity-program-files-present',
                    'service-identity-path-matches'
                )) {
                    $safeStages.Add("health-rpc:$($Matches.stage)")
                }
                continue
            }
            '^package:(generated-warp-started|generated-warp-runtime-started|generated-warp-runtime-active|generated-warp-runtime-stop-started|generated-warp-runtime-stop-completed|health-check-started|health-verified|warp-rollback-started|warp-rollback-verified|hev-started|hev-first-start|hev-reconnect|hev-http-dns-verified|hev-route-restored|hev-reconnect-verified)$' {
                $safeStages.Add($line)
                continue
            }
            '^package:failed type=[A-Za-z0-9.$]+$' { $safeStages.Add('package:failed'); continue }
            '^process-created pid=[0-9]+$' { $safeStages.Add('process-created'); continue }
            '^(process-resumed|process-exited|process-wait-timeout|deadline-expired)$' {
                $safeStages.Add($line)
                continue
            }
        }
        if ($safeStages.Count -gt 40) { $safeStages.RemoveAt(0) }
    }
    if ($safeStages.Count -eq 0) { return 'no recognized stage marker' }
    return $safeStages -join ', '
}
