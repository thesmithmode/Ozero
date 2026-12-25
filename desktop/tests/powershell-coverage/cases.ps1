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
$f.paths['installed-runtime-owner.txt'] = $true
$f.dump = 'ozero-network-service-installer-v1'
& $remove $pin.ToLowerInvariant()
if ($f.imports -ne 1 -or $f.status -ne 'Stopped' -or ($f.transitions -join ',') -ne 'Stopped/60') {
    throw 'Uninstall must load the module and wait for the broker to stop'
}
Check-Log '^stop,delete,remove Ozero,remove installed-runtime-owner.txt$'
if (!$f.paths.NetworkService) { throw 'Uninstall removed unfamiliar service data' }
Reset-Fixture
$f = $global:ozFake
$f.status = 'Running'
$f.paths.Ozero = $f.paths.NetworkService = $f.paths['installed-runtime-owner.txt'] = $f.paths['installed-msi-owner.txt'] = $true
$f.dump = 'ozero-network-service-installer-v1'
Expect-Error 'ownership conflicts with an MSI' { & $remove $pin }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.status = 'Running'
$f.paths.OzeroServiceApp = $f.paths.NetworkService = $f.paths['installed-runtime-owner.txt'] = $true
$f.dump = 'ozero-network-service-installer-v1'
$f.executable = Join-Path $f.ProgramFiles 'OzeroServiceApp/Ozero.exe'
$f.image = '"{0}" --windows-network-service' -f $f.executable
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = '{01234567-89AB-CDEF-0123-456789ABCDEF}'; DisplayName = 'Ozero'; WindowsInstaller = 1 })
& $remove $pin -Standalone
Check-Log '^stop,delete,remove OzeroServiceApp,remove installed-runtime-owner.txt$'
if ($f.registryEntries.Count -ne 1) { throw 'Standalone removal changed the MSI registration' }
Reset-Fixture
$f = $global:ozFake
$f.status = 'Running'
$f.paths.OzeroServiceApp = $f.paths.NetworkService = $f.paths['installed-runtime-owner.txt'] = $true
$f.dump = 'ozero-network-service-installer-v1'
Expect-Error 'different runtime' { & $remove $pin -Standalone }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.status = 'Running'
$f.paths['OzeroServiceApp.update-backup'] = $true
Expect-Error 'previous update left recovery data' { & $remove $pin -Standalone }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.status = 'Running'
$f.paths.Ozero = $f.paths.NetworkService = $f.paths['installed-runtime-owner.txt'] = $true
$f.dump = 'ozero-network-service-installer-v1'
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = '{01234567-89AB-CDEF-0123-456789ABCDEF}'; DisplayName = 'Ozero'; WindowsInstaller = 1 })
Expect-Error 'ownership conflicts with an MSI' { & $remove $pin }
Check-Log '^$'

Reset-Fixture
$f = $global:ozFake
$f.status = 'Running'
$f.paths.Ozero = $f.paths.NetworkService = $true
& $remove $pin
Check-Log '^stop,delete$'
if (!$f.paths.NetworkService) { throw 'Uninstall removed unfamiliar service data' }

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
$f.rootAttributes = [IO.FileAttributes]::ReparsePoint
Expect-Error 'root cannot be a reparse point' { Verify-Package }
$f.rootAttributes = 0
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

# Registry ownership detection distinguishes absent, valid, and ambiguous products.
Reset-Fixture
if (Get-OzeroMsiProductCode) { throw 'Unexpected MSI ownership' }
$f = $global:ozFake
$f.is64BitProcess = $false
Expect-Error '64-bit PowerShell process' { Get-OzeroMsiProductCode }
$f.is64BitProcess = $true
$guid = '{01234567-89AB-CDEF-0123-456789ABCDEF}'
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = $guid; DisplayName = 'Ozero'; WindowsInstaller = 1 })
if ((Get-OzeroMsiProductCode) -ne $guid) { throw 'MSI product code was not found' }
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = 'other'; DisplayName = 'Ozero'; WindowsInstaller = 0 })
Expect-Error 'ambiguous Ozero product' { Get-OzeroMsiProductCode }
$f.registryEntries = @(
    [pscustomobject]@{ PSPath = 'Registry::test1'; PSChildName = $guid; DisplayName = 'Ozero'; WindowsInstaller = 1 },
    [pscustomobject]@{ PSPath = 'Registry::test2'; PSChildName = $guid; DisplayName = 'Ozero'; WindowsInstaller = 1 }
)
Expect-Error 'Multiple Ozero MSI' { Get-OzeroMsiProductCode }
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = 'other'; DisplayName = 'Other'; WindowsInstaller = 1 })
if (Get-OzeroMsiProductCode) { throw 'Unrelated product was treated as Ozero' }
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = 'other'; DisplayName = 'Other'; InstallLocation = (Join-Path $f.ProgramFiles 'Ozero'); WindowsInstaller = 1 })
Expect-Error 'ambiguous Ozero product' { Get-OzeroMsiProductCode }
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = 'other'; DisplayName = 'Ozero Plus'; WindowsInstaller = 1 })
Expect-Error 'ambiguous Ozero product' { Get-OzeroMsiProductCode }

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
$f.status = $null
$f.paths.Ozero = $true
$f.paths.'Ozero.exe' = $true
$f.paths.app = $true
& $install $pin $hash
Check-Log '/grant:r,/inheritance:r,/setowner,create,sdset,description,failure,/inheritance:r,/setowner,/inheritance:r,/setowner,start$'
Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.paths.Ozero = $f.paths['Ozero.exe'] = $f.paths.app = $true
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = $guid; DisplayName = 'Ozero'; WindowsInstaller = 1 })
& $install $pin $hash
Check-Log 'write installed-msi-owner.txt,start$'
Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.paths.Ozero = $f.paths['Ozero.exe'] = $f.paths.app = $true
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = $guid; DisplayName = 'Ozero'; WindowsInstaller = 1 })
$f.fail = 'start'
Expect-Error 'start Ozero' { & $install $pin $hash }
Check-Log 'remove installed-msi-owner.txt$'
if (!$f.paths.Ozero) { throw 'Failed install removed the MSI application' }
Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.paths.Ozero = $true
$f.paths['installed-msi-owner.txt'] = $true
Expect-Error 'MSI ownership marker exists' { & $install $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.paths.Ozero = $true
$f.paths['installed-runtime-owner.txt'] = $true
Expect-Error 'runtime marker already exists' { & $install $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.installRootAttributes = [IO.FileAttributes]::ReparsePoint
Expect-Error 'Installation root cannot be a reparse point' { & $install $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.paths.Ozero = $true
Expect-Error 'incomplete' { & $install $pin $hash }
Reset-Fixture
$f = $global:ozFake
Expect-Error 'already exists' { & $install $pin $hash }
Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = $guid; DisplayName = 'Ozero'; WindowsInstaller = 1 })
Expect-Error 'MSI registration exists without its runtime' { & $install $pin $hash }
Check-Log '^$'
Expect-Error 'MSI registration exists' { & $install $pin $hash -Standalone }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.mkdirError = $true
Expect-Error 'mkdir failed' { & $install $pin $hash }
Check-Log '^$'
$f.mkdirError = $false
& $install $pin $hash
Check-Log '/grant:r,/inheritance:r,/setowner,create,sdset,description,failure,/inheritance:r,/setowner,/inheritance:r,/setowner,write installed-runtime-owner.txt,start$'
if ($f.image -cne ('"{0}" --windows-network-service' -f (Join-Path (Join-Path $f.ProgramFiles 'Ozero') 'Ozero.exe'))) {
    throw 'Installer did not register the exact quoted service image path.'
}
if ($f.serviceStartName -cne 'LocalSystem') { throw 'Installer did not verify LocalSystem service ownership.' }

Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.servicePathMismatch = $true
Expect-Error 'unexpected image path or service account' { & $install $pin $hash }
Check-Log 'create,delete,query,remove Ozero$'

Reset-Fixture
$f = $global:ozFake
$f.status = $null
$f.serviceStartNameMismatch = $true
Expect-Error 'unexpected image path or service account' { & $install $pin $hash }
Check-Log 'create,delete,query,remove Ozero$'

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
    elseif ($cmd -eq 'start') { Check-Log 'stop,delete,query,sleep,query,remove installed-runtime-owner.txt,remove Ozero$' }
    else { Check-Log 'delete,query,sleep,query,remove Ozero$' }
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
Reset-Fixture
$f = $global:ozFake
$f.installRootAttributes = [IO.FileAttributes]::ReparsePoint
Expect-Error 'Service data directory cannot be a reparse point' { Set-OzeroServiceDataAcl (Join-Path $f.ProgramData 'Ozero/NetworkService') }
Check-Log '^$'
# Allow only trusted owners and read/execute for untrusted principals.
Reset-Fixture
$f = $global:ozFake
$f.aclRules = @(New-TestAclRule 'S-1-5-32-545' 0x1200A9)
Assert-OzeroSafeTree $sandbox
$f.aclRules = @(New-TestAclRule 'S-1-5-32-545' -2147483648)
Assert-OzeroSafeTree $sandbox
$f.aclRules = @(New-TestAclRule 'S-1-5-32-545' 0x1F01FF 'Deny')
Assert-OzeroSafeTree $sandbox
foreach ($right in @(0x2, 0x4, 0x10, 0x40, 0x100, 0x10000, 0x40000, 0x80000, 0x40000000, 0x10000000)) {
    $f.aclRules = @(New-TestAclRule 'S-1-5-32-545' $right)
    Expect-Error 'Untrusted write access' { Assert-OzeroSafeTree $sandbox }
}
$f.aclRules = @(New-TestAclRule 'S-1-5-32-544' 0x1F01FF)
Assert-OzeroSafeTree $sandbox
$inheritedOnly = New-TestAclRule 'S-1-3-0' 0x1F01FF
$inheritedOnly.PropagationFlags = [Security.AccessControl.PropagationFlags]::InheritOnly
$f.aclRules = @($inheritedOnly)
Assert-OzeroSafeTree $sandbox
$f.aclRules = @(New-TestAclRule 'S-1-5-32-544' 0x1F01FF)
$nested = Join-Path $sandbox 'nested'
$file = Join-Path $nested 'app.jar'
$f.safeItems[$sandbox] = @{ Attributes = 0; PSIsContainer = $true }
$f.safeItems[$nested] = @{ Attributes = 0; PSIsContainer = $true }
$f.safeItems[$file] = @{ Attributes = 0; PSIsContainer = $false }
$f.safeChildren[$sandbox] = @(@{ FullName = $nested })
$f.safeChildren[$nested] = @(@{ FullName = $file })
$f.aclRulesByPath[$file] = @(New-TestAclRule 'S-1-5-32-545' 0x2)
Expect-Error 'Untrusted write access' { Assert-OzeroSafeTree $sandbox }
$f.aclRulesByPath[$file] = @(New-TestAclRule 'S-1-5-32-545' 0x1200A9)
Assert-OzeroSafeTree $sandbox
$f.safeItems[$nested] = @{ Attributes = [IO.FileAttributes]::ReparsePoint; PSIsContainer = $true }
Expect-Error 'Untrusted reparse point' { Assert-OzeroSafeTree $sandbox }
$f.safeItems.Clear()
$f.safeChildren.Clear()
$f.aclRulesByPath.Clear()
$f.aclOwner = 'S-1-5-21-100-100-100-1000'
Expect-Error 'Untrusted owner' { Assert-OzeroSafeTree $sandbox }
$f.aclOwner = 'S-1-5-18'
$f.aclFailure = $true
Expect-Error 'ACL unavailable' { Assert-OzeroSafeTree $sandbox }
$f.aclFailure = $false
$f.rootAttributes = [IO.FileAttributes]::ReparsePoint
Expect-Error 'Untrusted reparse point' { Assert-OzeroSafeTree $sandbox }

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
Expect-Error 'runtime is missing' { & $update $pin $hash -Standalone }
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.paths['installed-msi-owner.txt'] = $true
Expect-Error 'MSI-managed' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.registryEntries = @([pscustomobject]@{ PSPath = 'Registry::test'; PSChildName = $guid; DisplayName = 'Ozero'; WindowsInstaller = 1 })
Expect-Error 'MSI registration exists' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.registryError = $true
Expect-Error 'registry access denied' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.installedManifestMissing = $true
Expect-Error 'Runtime ownership is ambiguous' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.installedSignatureStatus = 'HashMismatch'
Expect-Error 'installed launcher signature' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.filesByPath[(Join-Path $f.ProgramFiles 'Ozero')] = @('Ozero.exe', 'package.sha256', 'user-file.txt')
Expect-Error 'file set' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.image = 'unexpected'
Expect-Error 'different runtime' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.status = 'Running'
$f.pid = 0
Expect-Error 'service process could not be identified' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.executable = Join-Path $sandbox 'unexpected.exe'
Expect-Error 'process uses a different runtime' { & $update $pin $hash }
Check-Log '^$'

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
& $update $pin $hash -KeepBackup
if (!$f.paths.Ozero -or !$f.paths['Ozero.update-backup']) { throw 'Two-phase update did not retain the previous runtime' }
if ($f.log -contains 'remove Ozero.update-backup') { throw 'Two-phase update deleted its rollback copy' }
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
$f.executableAfterRestart = Join-Path $sandbox 'unexpected.exe'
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
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $f.paths['Ozero.update-staged'] = $true
Expect-Error 'previous service update staging directory exists' { & $update $pin $hash }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths['Ozero.exe'] = $f.paths.Ozero = $true
$f.stagedRootAttributes = [IO.FileAttributes]::ReparsePoint
Expect-Error 'staging directory is a reparse point' { & $update $pin $hash }
Check-Log '^$'

foreach ($leaf in 'network-lease.bin','dns-recovery.bin','warp-lease.bin','HevRuntime') {
    Reset-Fixture
    $global:ozFake.paths[$leaf] = $true
    Expect-Error 'unrecovered' { & $remove $pin }
    Check-Log '^$'
}
Reset-Fixture
$f = $global:ozFake
$f.paths.Ozero = $f.paths.NetworkService = $f.paths['installed-runtime-owner.txt'] = $true
$f.dump = 'ozero-network-service-installer-v1'
$f.filesByPath[(Join-Path $f.ProgramFiles 'Ozero')] = @('Ozero.exe', 'package.sha256', 'user-file.txt')
Expect-Error 'file set' { & $remove $pin }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths.Ozero = $f.paths.NetworkService = $f.paths['installed-runtime-owner.txt'] = $true
$f.dump = 'ozero-network-service-installer-v1'
$f.installedManifestMissing = $true
Expect-Error 'Installed package manifest is missing' { & $remove $pin }
Check-Log '^$'
Reset-Fixture
$f = $global:ozFake
$f.paths.NetworkService = $true
$f.safeChildren[(Join-Path $f.ProgramData 'Ozero/NetworkService')] = @()
& $remove $pin
Check-Log 'remove NetworkService$'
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
$f.paths['installed-runtime-owner.txt'] = $true
$f.dump = 'ozero-network-service-installer-v1'
& $remove $pin
Check-Log 'delete,remove Ozero,remove installed-runtime-owner.txt$'
if (!$f.paths.NetworkService) { throw 'Uninstall removed unfamiliar service data' }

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
