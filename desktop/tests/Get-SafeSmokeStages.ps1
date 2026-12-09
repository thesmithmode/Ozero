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
        if ($line -match '^package:(?<stage>[A-Za-z0-9-]+)$') {
            $stage = $Matches.stage
            $packageStages = @(
                'generated-warp-started', 'generated-warp-runtime-started', 'generated-warp-runtime-active',
                'generated-warp-runtime-stop-started', 'generated-warp-runtime-stop-completed',
                'health-check-started', 'health-verified', 'warp-rollback-started', 'warp-rollback-verified',
                'hev-started', 'hev-first-start', 'hev-reconnect', 'hev-http-dns-verified',
                'hev-route-restored', 'hev-reconnect-verified', 'warp-egress-plan-verified',
                'warp-synthetic-connect-started', 'warp-synthetic-session-verified',
                'warp-synthetic-cleanup-verified', 'warp-installed-connect-started',
                'warp-installed-connect-verified', 'warp-installed-snapshot-verified',
                'warp-installed-egress-verified', 'warp-installed-cleanup-verified',
                'broker-health-check-started', 'broker-health-check-failed', 'broker-health-verified'
            )
            $safePattern = '^(warp-installed-(connect-threw-(NONE|ROUTE_CONFIGURATION|SECURITY|ILLEGAL_ARGUMENT|ILLEGAL_STATE|IO|UNSUPPORTED|NATIVE_LINKAGE|OTHER)|result-(ACTIVE|CANCELLED|FAILED_CLEANUP_COMPLETE|FAILED_CLEANUP_PENDING|NOT_STARTED)|failure-(NONE|ROUTE_CONFIGURATION|SECURITY|ILLEGAL_ARGUMENT|ILLEGAL_STATE|IO|UNSUPPORTED|NATIVE_LINKAGE|OTHER))|' +
                'warp-(installed|synthetic)-cleanup-attempt-[12]-(started|succeeded|failed)|' +
                'warp-client-(route-plan-build-started|route-plan-built|runtime-config-built|broker-pipe-open-stage-unclassified|broker-pipe-wait-started|broker-pipe-handle-create-started|broker-service-identity-check-started|broker-program-files-present|broker-program-files-missing|broker-service-identity-matched|broker-service-identity-rejected|broker-service-identity-verified|active-lease-health-entered|active-lease-health-failed|active-lease-health-returned|pipe-open-entered|pipe-open-returned|health-check-failed|pipe-close-entered|pipe-closed|broker-(pipe-wait|pipe-handle-create|service-pid-query|scm-open|scm-service-open|scm-service-status|scm-config-size|scm-config)-(succeeded|result-unavailable|win32-unknown|win32-[0-9]{1,5}|failed-win32-[0-9]{1,5})|' +
                'broker-health-(active-lease-health-entered|active-lease-health-failed|active-lease-health-returned|pipe-open-entered|pipe-open-returned|health-check-failed|pipe-close-entered|pipe-closed|broker-pipe-open-stage-unclassified|broker-pipe-wait-started|broker-pipe-handle-create-started|broker-service-identity-check-started|broker-program-files-present|broker-program-files-missing|broker-service-identity-matched|broker-service-identity-rejected|broker-service-identity-verified|broker-(pipe-wait|pipe-handle-create|service-pid-query|scm-open|scm-service-open|scm-service-status|scm-config-size|scm-config)-(succeeded|result-unavailable|win32-unknown|win32-[0-9]{1,5}|failed-win32-[0-9]{1,5}))$'
            if ($stage -in $packageStages -or $stage -match $safePattern) { $safeStages.Add($line) }
            continue
        }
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
