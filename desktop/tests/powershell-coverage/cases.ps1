function Expect-Error($pattern, [scriptblock]$action) {
    try { & $action } catch {
        if ($_.Exception.Message -notmatch $pattern) { throw }
        return
    }
    throw "Expected error matching $pattern"
}
function Check-Log($pattern) {
    $log = $global:ozFake.log -join ','
    if ($log -notmatch $pattern) { throw "Expected $pattern in <$log>" }
}
# Run before any test imports the package module into the parent scope.
foreach ($mode in 'invalid','publisher','unsigned') {
    Reset-Fixture
    $f = $global:ozFake
    $f.status = 'Running'
    switch ($mode) {
        invalid { $f.moduleStatus = 'HashMismatch' }
        publisher { $f.modulePin = 'C' * 40 }
        unsigned { $f.moduleStatus = 'NotSigned'; $f.modulePin = $null }
    }
    Expect-Error 'signature.*NetworkServicePackage\.psm1' { & $remove $pin }
    if ($f.signatures.Count -ne 2 -or $f.signatures[0] -ne $remove -or $f.signatures[1] -ne $module) {
        throw 'Uninstall must check itself and its sibling module in order'
    }
    if ($f.imports -or $f.serviceQueries) { throw 'Untrusted module reached import or service lookup' }
    Check-Log '^$'
}
Reset-Fixture
$f = $global:ozFake
$f.status = 'Running'
$f.paths.Ozero = $f.paths.NetworkService = $true
& $remove $pin.ToLowerInvariant()
if ($f.imports -ne 1 -or $f.status -ne 'Stopped' -or ($f.transitions -join ',') -ne 'Stopped/60') {
    throw 'Uninstall must load the module and wait for the broker to stop'
}
Check-Log '^stop,delete,remove Ozero,remove NetworkService$'

foreach ($mode in 'stop','timeout','journal') {
    Reset-Fixture
    $f = $global:ozFake
    $f.status = 'Running'
    $f.paths.Ozero = $f.paths.NetworkService = $true
    $pattern = switch ($mode) {
        stop { $f.stopError = $true; 'Stop request failed.*stop failed' }
        timeout { $f.timeout = $true; 'Running -> Stopped timed out after 60 seconds' }
        journal { $f.paths['network-lease.bin'] = $true; 'unrecovered network state' }
    }
    Expect-Error $pattern { & $remove $pin }
    Check-Log '^stop$'
    if (!$f.paths.Ozero -or !$f.paths.NetworkService) { throw 'Uninstall removed recovery files prematurely' }
}
Reset-Fixture
Import-Module $module -Force
Test-OzeroPackage $sandbox $hash $pin
function Verify-Package { Test-OzeroPackage $sandbox $hash $pin }
Expect-Error 'release-pinned' { Test-OzeroPackage $sandbox bad $pin }
Expect-Error 'thumbprint' { Test-OzeroPackage $sandbox $hash bad }
Expect-Error 'manifest hash' { Test-OzeroPackage $sandbox ('C'*64) $pin }
$f = $global:ozFake
$f.missing = $true
Expect-Error 'manifest is missing' { Verify-Package }
$f.missing = $false
$f.attributes = [IO.FileAttributes]::ReparsePoint
Expect-Error 'reparse point' { Verify-Package }
$f.attributes = 0
$f.manifest = 'bad'
Expect-Error 'manifest format' { Verify-Package }
foreach ($path in '../escape','package.sha256','/absolute') {
    $f.manifest = "$hash  $path"
    Expect-Error 'invalid relative' { Verify-Package }
}
$f.manifest = "$hash  Ozero.exe","$hash  ozero.exe"
Expect-Error 'duplicate' { Verify-Package }
$f.manifest = "$hash  Ozero.exe","$hash  other"
Expect-Error 'file set' { Verify-Package }
$f.manifest = "$hash  other"
Expect-Error 'digest' { Verify-Package }
$f.files = 'other','package.sha256'
Expect-Error 'launcher' { Verify-Package }
Reset-Fixture
$global:ozFake.pin = 'wrong'
Expect-Error 'Ozero.exe signature' { Verify-Package }

foreach ($script in $install,$update,$remove) {
    $extra = if ($script -eq $remove) { @{} } else { @{ExpectedPackageManifestSha256 = $hash} }
    Reset-Fixture
    Expect-Error 'thumbprint' { & $script bad @extra }
    $global:ozFake.pin = 'wrong'
    Expect-Error 'signature' { & $script $pin @extra }
    $global:ozFake.pin = $pin
    $global:ozFake.admin = $false
    Expect-Error 'elevated' { & $script $pin @extra }
    Check-Log '^$'
}
Reset-Fixture
$f = $global:ozFake
$f.paths.Ozero = $true
Expect-Error 'already installed' { & $install $pin $hash }
$f.paths.Ozero = $false
Expect-Error 'already exists' { & $install $pin $hash }
$f.status = $null
$f.mkdirError = $true
Expect-Error 'mkdir failed' { & $install $pin $hash }
Check-Log '^$'
$f.mkdirError = $false
& $install $pin $hash
Check-Log '/grant:r,/inheritance:r,/setowner,create,sdset,description,failure,/inheritance:r,/setowner,/inheritance:r,/setowner,start$'

$failures = @{
    create = 'register'
    sdset = 'restrict'
    description = 'description'
    failure = 'automatic'
    start = 'start Ozero'
}
foreach ($cmd in $failures.Keys) {
    Reset-Fixture
    $f = $global:ozFake
    $f.status = $null
    $f.fail = $cmd
    $f.queries.Enqueue(1072)
    Expect-Error $failures[$cmd] { & $install $pin $hash }
    if ($cmd -eq 'create') { Check-Log 'create,remove Ozero$' }
    else { Check-Log 'stop,delete,query,sleep,query,remove Ozero$' }
}
foreach ($mode in 'stop','delete','query','timeout') {
    Reset-Fixture
    $f = $global:ozFake
    $f.status = $null
    $f.fail = 'start',$mode
    if ($mode -eq 'stop') { $f.stopError = $true }
    if ($mode -eq 'timeout') { $f.deadline = [datetime]::MinValue }
    Expect-Error 'package files were preserved.*Could not start' { & $install $pin $hash }
    if (!$f.paths.Ozero) { throw 'Cleanup removed runtime prematurely' }
}
foreach ($cmd in '/grant:r','/inheritance:r','/setowner') {
    Reset-Fixture
    $global:ozFake.failAcl = $cmd
    Expect-Error 'Could not' { Set-OzeroInstallAcl $sandbox }
    Check-Log "$cmd$"
    if ($cmd -ne '/grant:r') {
        Expect-Error 'service data directory' { Set-OzeroServiceDataAcl (Join-Path $sandbox 'data') }
        Check-Log "$cmd$"
    }
}

Reset-Fixture
Expect-Error 'runtime is missing' { & $update $pin $hash }
foreach ($mode in 'sdset','failure','move','acl','success') {
    Reset-Fixture
    $f = $global:ozFake
    $f.paths['Ozero.exe'] = $true
    $f.paths.Ozero = $true
    $f.fail = $mode
    switch ($mode) {
        success {
            $f.status = 'Running'
            & $update $pin $hash
            if (!(($f.aclPaths -join ',') -match 'NetworkService')) { throw 'Service data ACL was not applied' }
            Check-Log 'copy.*stop,move Ozero Ozero.update-backup,move Ozero.update-staged Ozero,sdset,failure,restart,remove Ozero.update-staged,remove Ozero.update-backup$'
        }
        acl {
            $f.failAcl = '/grant:r'
            Expect-Error 'secure' { & $update $pin $hash }
            Check-Log '/grant:r,remove Ozero.update-staged$'
        }
        move {
            $f.failMove = 'Ozero.update-staged'
            Expect-Error 'move failed' { & $update $pin $hash }
            Check-Log 'move Ozero.update-backup Ozero,remove Ozero.update-staged$'
        }
        default {
            Expect-Error $failures[$mode] { & $update $pin $hash }
            Check-Log 'remove Ozero,move Ozero.update-backup Ozero,remove Ozero.update-staged$'
        }
    }
}
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.status = 'Running'
$f.fail = 'failure'
Expect-Error $failures.failure { & $update $pin $hash }
Check-Log 'remove Ozero,move Ozero.update-backup Ozero,restart,remove Ozero.update-staged$'

Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.status = 'Running'
$f.fail = 'failure'
$f.startError = $true
Expect-Error 'restart failed' { & $update $pin $hash }
if (!$f.paths.Ozero) { throw 'Rollback lost the old service version' }

Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.status = 'Running'
$f.stopError = $true
Expect-Error 'Stop request failed' { & $update $pin $hash }
if (!$f.paths.Ozero -or $f.paths['Ozero.update-backup']) { throw 'Failed stop changed the installed version' }
Check-Log 'stop,remove Ozero\.update-staged$'
if ($f.log -match '^(move |restart$)') { throw 'Failed stop changed the service' }

Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.status = 'Running'
$f.startMakesRunning = $true
$f.failStopAt = 2
$f.executable = Join-Path $sandbox 'unexpected.exe'
Expect-Error 'Stop request failed' { & $update $pin $hash }
if (!$f.paths.Ozero -or !$f.paths['Ozero.update-backup']) { throw 'Failed stop removed a service version' }
Check-Log 'restart,stop,remove Ozero.update-staged$'

Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.status = 'Running'
$f.failRemove = 'Ozero.update-backup'
Expect-Error 'partial cleanup failed' { & $update $pin $hash }
if (!$f.paths.Ozero -or !$f.paths['Ozero.update-backup']) { throw 'Cleanup damaged the running installation' }
Check-Log 'restart,remove Ozero.update-staged,remove Ozero.update-backup$'

Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $f.paths['Ozero.update-backup'] = $true
$f.status = 'Running'
Expect-Error 'previous service update backup' { & $update $pin $hash }
Check-Log '^$'

foreach ($leaf in 'network-lease.bin','dns-recovery.bin','warp-lease.bin','HevRuntime') {
    Reset-Fixture
    $global:ozFake.paths[$leaf] = $true
    Expect-Error 'unrecovered' { & $remove $pin }
    Check-Log '^$'
}
Reset-Fixture
$f = $global:ozFake
$f.status = $null
& $remove $pin
Check-Log '^$'
$f.status = 'Running'
$f.fail = 'delete'
Expect-Error 'registration' { & $remove $pin }
Check-Log '^stop,delete$'
$f.fail = $null
$f.paths.Ozero = $f.paths.NetworkService = $true
& $remove $pin
Check-Log 'delete,remove Ozero,remove NetworkService$'

Reset-Fixture
$f = $global:ozFake
Stop-OzeroService broker
Check-Log '^$'
$f.status = 'Running'
$f.stopError = $f.loseSnapshot = $true
Expect-Error 'service snapshot unavailable.*stop failed' { Stop-OzeroService broker }
Check-Log '^stop$'
Reset-Fixture
$f = $global:ozFake
$expected = $f.executable
$f.executable = Join-Path $sandbox 'other.exe'
Expect-Error 'is running.*expected' { Wait-OzeroServiceTransition broker Running 3 $expected }
$f.image = 'wrong'
Expect-Error 'is configured.*expected' { Wait-OzeroServiceTransition broker Running 3 $expected }

foreach ($mode in 'missing','idle','absent','read','launch','hung','long','short') {
    Reset-Fixture
    $f = $global:ozFake
    $f.timeout = $true
    $f.paths['jcmd.exe'] = $mode -ne 'absent'
    $f.paths['startup-stage.txt'] = $f.paths['service-diagnostics.log'] = $mode -ne 'missing'
    $pattern = switch ($mode) {
        missing { $f.noSnapshot = $true; 'service snapshot unavailable.*No current startup stage' }
        idle { $f.pid = 0; 'ProcessId":0' }
        absent { 'Current recovery stage: boot\s+diagnosis' }
        read { $f.readError = $true; 'Startup stage unavailable: read failed\s+Recovery log unavailable: read failed' }
        launch { $f.launchError = $true; 'jcmd could not inspect service PID 123: launch failed' }
        hung { $f.hung = $true; 'jcmd timed out while inspecting service PID 123' }
        long { $f.dump = 'x' * 8100; 'JVM thread dump:\s+x{8000}\.' }
        short { $f.RUNNER_TEMP = $null; 'JVM thread dump:\s+threads' }
    }
    Expect-Error $pattern { Wait-OzeroServiceTransition broker Running 3 }
    if ($mode -in 'missing','idle','absent') { Check-Log '^$' }
    else {
        Check-Log 'remove ozero-service-startup-jcmd.out,remove ozero-service-startup-jcmd.err$'
        if ($mode -eq 'hung') { Check-Log '^kill,' }
    }
}
