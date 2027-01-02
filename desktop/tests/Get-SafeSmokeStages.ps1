function Assert-PacketSmokeStages {
    param([Parameter(Mandatory = $true)][string]$Path)
    $file = Get-Item -LiteralPath $Path -ErrorAction Stop
    if ($file.PSIsContainer -or $file.Length -gt 1048576) { throw 'Packet smoke stage file is invalid.' }
    $lines = @(Get-Content -LiteralPath $Path -ErrorAction Stop)
    foreach ($kind in @('urnetwork', 'fptn')) {
        foreach ($stage in @('device-ready', 'echo-verified', 'routes-restored')) {
            $expected = "package:$kind-packet-$stage"
            if (@($lines | Where-Object { $_ -ceq $expected }).Count -ne 2) {
                throw 'Required Windows packet smoke stages are incomplete.'
            }
        }
    }
    foreach ($stage in @('direct-policy-active', 'direct-https-dns-verified', 'direct-routes-restored')) {
        if (@($lines | Where-Object { $_ -ceq "package:$stage" }).Count -ne 1) {
            throw 'Required Windows Direct smoke stages are incomplete.'
        }
    }
    $pipeProbeStages = @($lines | Where-Object {
        $_ -cin @('package:pipe-probe-ok', 'package:pipe-probe-access-denied', 'package:pipe-probe-other-error',
            'package:pipe-probe-invalid-handles', 'package:pipe-probe-close-failed', 'package:pipe-probe-unavailable')
    })
    if ($pipeProbeStages.Count -ne 1) { throw 'Required Windows pipe probe stage is incomplete.' }
}

function Get-SafeSmokeStages {
    param([Parameter(Mandatory = $true)][string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return 'no stage marker' }
    try {
        $lines = @(Get-Content -LiteralPath $Path -ErrorAction Stop)
    } catch {
        return 'stage summary unavailable'
    }
    $safeStages = [System.Collections.Generic.List[string]]::new()
    $earlyPipeStages = [ordered]@{}
    $packageLinePattern = '^package:([A-Za-z0-9_-]+)$'
    $mainLinePattern = '^main-entered$'
    $healthEnteredPattern = '^health-rpc-entered(?: request=[0-9a-fA-F-]{36} clientPid=[0-9]+)?$'
    $healthReturnedPattern = '^health-rpc-returned(?: request=[0-9a-fA-F-]{36} clientPid=[0-9]+)?$'
    $healthClientPattern = '^request=[0-9a-fA-F-]{36} clientPid=[0-9]+ client:([A-Za-z0-9-]+)(?: category=(IO|SECURITY|INVALID_ARGUMENT|INVALID_STATE|OTHER)| [A-Za-z0-9]+=(?:true|false|[0-9]+))*$'
    $packageFailurePattern = '^package:failed type=([A-Za-z0-9]{1,64})$'
    $processCreatedPattern = '^process-created pid=[0-9]+$'
    $processLifecyclePattern = '^(process-resumed|process-exited|process-wait-timeout|deadline-expired)$'
    $packageStages = @(
        'generated-warp-started', 'generated-warp-runtime-started', 'generated-warp-runtime-active',
        'generated-warp-runtime-stop-started', 'generated-warp-runtime-stop-completed',
        'health-check-started', 'health-verified', 'warp-rollback-started', 'warp-rollback-verified',
        'warp-rollback-production-start-failed', 'warp-rollback-service-verification-failed',
        'warp-rollback-failure-injected',
        'hev-started', 'hev-first-start', 'hev-reconnect', 'hev-routes-installed',
        'hev-http-connected', 'hev-http-request-sent', 'hev-http-response-headers-received',
        'hev-http-response-status-verified', 'hev-http-response-body-received',
        'hev-http-verified', 'hev-http-dns-verified',
        'hev-route-restored', 'hev-reconnect-verified', 'warp-egress-plan-verified',
        'urnetwork-packet-control-open-started', 'urnetwork-packet-control-open-completed',
        'urnetwork-packet-service-start-requested', 'urnetwork-packet-service-start-accepted',
        'urnetwork-packet-data-open-started', 'urnetwork-packet-data-open-completed',
        'urnetwork-packet-device-ready', 'urnetwork-packet-echo-verified',
        'urnetwork-packet-routes-restored', 'urnetwork-packet-classifier-resource-verified',
        'fptn-packet-control-open-started', 'fptn-packet-control-open-completed',
        'fptn-packet-service-start-requested', 'fptn-packet-service-start-accepted',
        'fptn-packet-data-open-started', 'fptn-packet-data-open-completed',
        'fptn-packet-device-ready', 'fptn-packet-echo-verified', 'fptn-packet-routes-restored',
        'pipe-probe-ok', 'pipe-probe-access-denied', 'pipe-probe-other-error',
        'pipe-probe-invalid-handles', 'pipe-probe-close-failed', 'pipe-probe-unavailable',
        'direct-extracting', 'direct-configuring', 'direct-starting', 'direct-dns-verified',
        'direct-failed-classifier-rpc', 'direct-failed-classifier-prepare', 'direct-failed-classifier-timeout',
        'direct-failed-classifier-rejected', 'direct-failed-classifier-state', 'direct-failed-classifier-start',
        'direct-failed-classifier-cleanup', 'direct-failed-hev-start', 'direct-failed-config-timeout',
        'direct-failed-config-rejected', 'direct-failed-config-empty', 'direct-failed-config-create-error',
        'direct-failed-executable-unavailable', 'direct-failed-executable-not-executable',
        'direct-failed-validation-interrupted', 'direct-failed-validation-error',
        'direct-failed-validation-access-denied', 'direct-failed-validation-file-missing',
        'direct-failed-validation-path-missing', 'direct-failed-validation-invalid-executable',
        'direct-failed-validation-elevation-required', 'direct-failed-validation-win32-other',
        'direct-failed-validation-launch-io', 'direct-failed-validation-launch-pipe',
        'direct-failed-validation-launch-pipe-access-denied', 'direct-failed-validation-launch-pipe-invalid-handle',
        'direct-failed-validation-launch-pipe-memory', 'direct-failed-validation-launch-pipe-invalid-parameter',
        'direct-failed-validation-launch-pipe-resources', 'direct-failed-validation-launch-pipe-other',
        'direct-failed-validation-launch-access-denied',
        'direct-failed-validation-launch-file-missing', 'direct-failed-validation-launch-path-missing',
        'direct-failed-validation-launch-invalid-executable', 'direct-failed-validation-launch-elevation-required',
        'direct-failed-validation-launch-win32-other', 'direct-failed-validation-launch-other-io',
        'direct-failed-validation-output-io', 'direct-failed-validation-stdin-open-io',
        'direct-failed-validation-stdin-write-io', 'direct-failed-validation-stdin-close-io',
        'direct-failed-validation-wait-io',
        'direct-failed-validation-io', 'direct-failed-validation-security', 'direct-failed-validation-state',
        'direct-failed-validation-argument', 'direct-failed-validation-unsupported', 'direct-failed-validation-null',
        'direct-failed-validation-unchecked-io',
        'direct-failed-validation-path-denied', 'direct-failed-validation-file-absent',
        'direct-failed-validation-filesystem', 'direct-failed-validation-thread-state',
        'direct-failed-validation-cancelled', 'direct-failed-validation-executor',
        'direct-failed-process-interrupted', 'direct-failed-process-not-started', 'direct-failed-process-timeout',
        'direct-failed-process-exit', 'direct-failed-process-start-error',
        'direct-failed-target-before-start', 'direct-failed-target-before-active',
        'direct-failed-broker-busy', 'direct-failed-listener', 'direct-failed-early-exit',
        'direct-failed-configuration', 'direct-failed-routes', 'direct-failed-io', 'direct-failed-startup',
        'direct-policy-active', 'direct-https-dns-verified', 'direct-routes-restored',
        'warp-synthetic-connect-started', 'warp-synthetic-session-verified',
        'warp-synthetic-cleanup-verified', 'warp-installed-connect-started',
        'warp-installed-connect-verified', 'warp-installed-snapshot-verified',
        'warp-installed-egress-verified', 'warp-installed-cleanup-verified',
        'broker-health-check-started', 'broker-health-check-failed', 'broker-health-verified',
        'hev-upstream-client-accepted', 'hev-upstream-socks-methods-received',
        'hev-upstream-socks-no-auth-response-sent', 'hev-upstream-client-idle-timeout',
        'hev-upstream-client-idle-closed', 'hev-upstream-socks-command-connect',
        'hev-upstream-socks-command-unsupported', 'hev-upstream-socks-command-rejected',
        'hev-upstream-socks-connect-received', 'hev-upstream-socks-connect-destination-verified',
        'hev-upstream-socks-connect-reply-sent', 'hev-upstream-socks-connect-accepted',
        'hev-upstream-http-request-received', 'hev-upstream-http-response-sent',
        'hev-upstream-dns-response-sent'
    )
    $packagePatterns = @(
        '^direct-child-probe-(profile-readable|cwd-readable|java-available|fallback-selected|child-available|attempted|started|stdin-closed|output-present|exited|exit-ok|cleanup-verified|unavailable)-(true|false)$',
        '^pipe-(early|runner|restricted)-token-dacl-(user-allow-present|user-allow-absent|null|unavailable)$',
        '^pipe-(early|late)-(inherited|noninherited)-pipe-probe-(ok|access-denied|other-error|invalid-handles|close-failed|unavailable)$',
        '^pipe-private-pipe-probe-(ok|access-denied|other-error|invalid-handles|close-failed|unavailable)$',
        '^warp-rollback-phase-(profile-and-route-plan|initial-route-snapshot|start-and-inject-failure|active-lease-route-snapshot|stop-failed-start-lease|stopped-state-check|restored-route-snapshot|tunnel-service-absence|final-cleanup-failed)$',
        '^warp-rollback-failure-(NONE|ROUTE_CONFIGURATION|SECURITY|ILLEGAL_ARGUMENT|ILLEGAL_STATE|IO|UNSUPPORTED|NATIVE_LINKAGE|OTHER)$',
        '^warp-client-(native-handover-started|native-handover-completed|native-handover-failed|broker-pipe-open-started|broker-pipe-open-completed|broker-start-request-started|broker-start-response-accepted|broker-start-client-failed|broker-lease-publication-started|broker-lease-published|request-write-entered|request-write-complete|response-read-entered|response-decoded|response-correlated)$',
        '^warp-client-response-rejected-code-(?:[1-9]|1[0-9]|2[0-6])$',
        '^warp-rollback-route-query-(requested|result-validated)$',
        '^warp-rollback-route-query-(launch-started|launch-failed|process-started|process-exited|output-read|output-read-failed)$',
        '^warp-rollback-route-query-launch-failed-(createprocess|createpipe)-error-(?:0|[1-9][0-9]{0,8}|[1-3][0-9]{9}|40[0-9]{8}|41[0-9]{8}|42[0-8][0-9]{7}|429[0-3][0-9]{6}|4294[0-8][0-9]{5}|42949[0-5][0-9]{4}|429496[0-6][0-9]{3}|4294967[01][0-9]{2}|42949672[0-8][0-9]|429496729[0-5])$',
        '^warp-rollback-route-query-launch-failed-unknown$',
        '^hev-upstream-client-failed-[A-Za-z0-9]{1,64}$',
        '^warp-installed-connect-threw-(NONE|ROUTE_CONFIGURATION|SECURITY|ILLEGAL_ARGUMENT|ILLEGAL_STATE|IO|UNSUPPORTED|NATIVE_LINKAGE|OTHER)$',
        '^warp-installed-result-(ACTIVE|CANCELLED|FAILED_CLEANUP_COMPLETE|FAILED_CLEANUP_PENDING|NOT_STARTED)$',
        '^warp-installed-failure-(NONE|ROUTE_CONFIGURATION|SECURITY|ILLEGAL_ARGUMENT|ILLEGAL_STATE|IO|UNSUPPORTED|NATIVE_LINKAGE|OTHER)$',
        '^warp-(installed|synthetic)-cleanup-attempt-[12]-(started|succeeded|failed)$',
        '^warp-client-(route-plan-build-started|route-plan-built|runtime-config-built)$',
        '^warp-client-(broker-pipe-open-stage-unclassified|broker-pipe-wait-started|broker-pipe-handle-create-started|broker-service-identity-check-started|broker-program-files-present|broker-program-files-missing|broker-service-identity-matched|broker-service-identity-rejected|broker-service-identity-verified|active-lease-health-entered|active-lease-health-failed|active-lease-health-returned|pipe-open-entered|pipe-open-returned|health-check-failed|pipe-close-entered|pipe-closed)$',
        '^warp-client-broker-(pipe-wait|pipe-handle-create|service-pid-query|scm-open|scm-service-open|scm-service-status|scm-config-size|scm-config)-(succeeded|result-unavailable|win32-unknown|win32-[0-9]{1,5}|failed-win32-[0-9]{1,5})$',
        '^broker-health-(active-lease-health-entered|active-lease-health-failed|active-lease-health-returned|pipe-open-entered|pipe-open-returned|health-check-failed|pipe-close-entered|pipe-closed|broker-pipe-open-stage-unclassified|broker-pipe-wait-started|broker-pipe-handle-create-started|broker-service-identity-check-started|broker-program-files-present|broker-program-files-missing|broker-service-identity-matched|broker-service-identity-rejected|broker-service-identity-verified)$',
        '^broker-health-broker-(pipe-wait|pipe-handle-create|service-pid-query|scm-open|scm-service-open|scm-service-status|scm-config-size|scm-config)-(succeeded|result-unavailable|win32-unknown|win32-[0-9]{1,5}|failed-win32-[0-9]{1,5})$'
    )
    $healthClientStages = @(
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
    )
    foreach ($line in $lines) {
        $safeStage = $null
        if ($line -match $packageLinePattern) {
            $stage = $Matches[1]
            if ($stage -in $packageStages -or @($packagePatterns | Where-Object { $stage -match $_ }).Count -gt 0) {
                $safeStage = $line
            }
        } elseif ($line -match $mainLinePattern) {
            $safeStage = 'main-entered'
        } elseif ($line -match $healthEnteredPattern) {
            $safeStage = 'health-rpc-entered'
        } elseif ($line -match $healthReturnedPattern) {
            $safeStage = 'health-rpc-returned'
        } elseif ($line -match $healthClientPattern) {
            $clientStage = $Matches[1]
            if ($clientStage -in $healthClientStages) { $safeStage = "health-rpc:$clientStage" }
        } elseif ($line -match $packageFailurePattern) {
            $safeStage = "package:failed type=$($Matches[1])"
        } elseif ($line -match $processCreatedPattern) {
            $safeStage = 'process-created'
        } elseif ($line -match $processLifecyclePattern) {
            $safeStage = $line
        }
        if ($null -ne $safeStage) {
            if ($safeStage -cmatch '^package:pipe-early-(inherited|noninherited)-pipe-probe-(ok|access-denied|other-error|invalid-handles|close-failed|unavailable)$') {
                $earlyPipeStages[$Matches[1]] = $safeStage
            } elseif ($safeStage -cmatch '^package:pipe-private-pipe-probe-(ok|access-denied|other-error|invalid-handles|close-failed|unavailable)$') {
                $earlyPipeStages['private'] = $safeStage
            } elseif ($safeStage -cmatch '^package:pipe-(early|runner|restricted)-token-dacl-(user-allow-present|user-allow-absent|null|unavailable)$') {
                $earlyPipeStages["$($Matches[1])-token-dacl"] = $safeStage
            } else {
                $safeStages.Add($safeStage)
                if ($safeStages.Count -gt 40) { $safeStages.RemoveAt(0) }
            }
        }
    }
    if ($safeStages.Count -eq 0 -and $earlyPipeStages.Count -eq 0) { return 'no recognized stage marker' }
    while ($safeStages.Count + $earlyPipeStages.Count -gt 40) { $safeStages.RemoveAt(0) }
    return (@($earlyPipeStages.Values) + @($safeStages)) -join ', '
}
