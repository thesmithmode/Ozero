param(
    [Parameter(Mandatory = $true)][ValidateSet('install', 'update', 'uninstall', 'unregister')][string]$Action,
    [Parameter(Mandatory = $true)][string]$Source,
    [Parameter(Mandatory = $true)][string]$Workspace,
    [Parameter(Mandatory = $true)][string]$ExpectedThumbprint,
    [Parameter(Mandatory = $true)][string]$ExpectedPackageManifestSha256,
    [Parameter(Mandatory = $true)][string]$Executable,
    [Parameter(Mandatory = $true)][string]$ExpectedBootstrapperSha256,
    [Parameter(Mandatory = $true)][string]$ExpectedInstallSha256,
    [Parameter(Mandatory = $true)][string]$ExpectedUpdateSha256,
    [Parameter(Mandatory = $true)][string]$ExpectedUninstallSha256,
    [Parameter(Mandatory = $true)][string]$ExpectedModuleSha256,
    [Parameter(Mandatory = $true)][string]$ExpectedScriptSha256
)
$ErrorActionPreference = 'Stop'
if ($ExpectedThumbprint -notmatch '^[A-Fa-f0-9]{40}$') {
    throw 'Release publisher and package pins are required.'
}
foreach ($hash in @($ExpectedPackageManifestSha256, $ExpectedBootstrapperSha256, $ExpectedInstallSha256,
        $ExpectedUpdateSha256, $ExpectedUninstallSha256, $ExpectedModuleSha256, $ExpectedScriptSha256)) {
    if ($hash -notmatch '^[A-Fa-f0-9]{64}$') { throw 'Release publisher and package pins are required.' }
}
function Assert-Publisher([string]$Path) {
    $signature = Get-AuthenticodeSignature -LiteralPath $Path
    if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Thumbprint -ne $ExpectedThumbprint) {
        throw "Installer component does not match the pinned publisher: $Path"
    }
}
function Assert-ProtectedWorkspace([string]$Path) {
    $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
    if (-not $item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'Installer workspace is not a real directory.'
    }
    $acl = Get-Acl -LiteralPath $item.FullName -ErrorAction Stop
    $trusted = @('S-1-5-18', 'S-1-5-32-544')
    if ($acl.GetOwner([Security.Principal.SecurityIdentifier]).Value -notin $trusted -or -not $acl.AreAccessRulesProtected) {
        throw 'Installer workspace owner or ACL is not protected.'
    }
    foreach ($entry in $acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])) {
        if ($entry.AccessControlType -eq [Security.AccessControl.AccessControlType]::Allow -and
            $entry.IdentityReference.Value -notin $trusted) {
            throw 'Installer workspace grants access to an untrusted principal.'
        }
    }
    return $item.FullName
}
function Copy-VerifiedInput([string]$From, [string]$To) {
    $root = Get-Item -LiteralPath $From -Force -ErrorAction Stop
    if (-not $root.PSIsContainer -or ($root.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'Package source root is not a real directory.'
    }
    if (Test-Path -LiteralPath $To) { throw 'Installer payload destination already exists.' }
    New-Item -ItemType Directory -Path $To -ErrorAction Stop | Out-Null
    $pending = [Collections.Generic.Stack[object]]::new()
    $pending.Push(@{ Source = $root.FullName; Destination = $To })
    [long]$totalBytes = 0; $fileCount = 0
    while ($pending.Count -gt 0) {
        $next = $pending.Pop()
        foreach ($entry in Get-ChildItem -LiteralPath $next.Source -Force -ErrorAction Stop) {
            if (($entry.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw 'Installer package contains a reparse point.' }
            $destination = Join-Path $next.Destination $entry.Name
            if ($entry.PSIsContainer) {
                New-Item -ItemType Directory -Path $destination -ErrorAction Stop | Out-Null
                $pending.Push(@{ Source = $entry.FullName; Destination = $destination })
            } else {
                $fileCount++
                if ($fileCount -gt 20000) { throw 'Installer package exceeds its resource limits.' }
                $input = [IO.File]::Open($entry.FullName, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::Read)
                try {
                    $totalBytes += $input.Length
                    if ($totalBytes -gt 4GB -or $input.Length -gt 1GB) { throw 'Installer package exceeds its resource limits.' }
                    $output = [IO.File]::Open($destination, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
                    try { $input.CopyTo($output) } finally { $output.Dispose() }
                } finally { $input.Dispose() }
            }
        }
    }
}

# Registry and installed setup paths are fixed, machine-wide and writable only
# by the same principals allowed to control the LocalSystem service.
$setupRoot = Join-Path $env:ProgramFiles 'OzeroServiceSetup'
$runtimeRoot = Join-Path $env:ProgramFiles 'OzeroServiceApp'
$stagedRoot = Join-Path $env:ProgramFiles 'OzeroServiceSetup.new'
$backupRoot = Join-Path $env:ProgramFiles 'OzeroServiceSetup.old'
$registryParent = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall'
$registryPath = Join-Path $registryParent 'OzeroServiceSetup'
$installedNames = @('Ozero-Service-Setup.exe', 'Invoke-ServiceBootstrap.ps1',
    'uninstall-network-service.ps1', 'NetworkServicePackage.psm1', 'registration-state.txt')
$uninstallCommand = '"{0}" --uninstall' -f (Join-Path $setupRoot 'Ozero-Service-Setup.exe')

function Get-RegistryKeyRelativePath([string]$Path) {
    $prefix = 'HKLM:\'
    if (-not $Path.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Registry ACL path is outside the local machine hive.'
    }
    $Path.Substring($prefix.Length)
}
function Get-RegistryAcl([string]$Path) {
    $relative = Get-RegistryKeyRelativePath -Path $Path
    $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey(
        [Microsoft.Win32.RegistryHive]::LocalMachine,
        [Microsoft.Win32.RegistryView]::Registry64
    )
    $key = $null
    try {
        if ($relative) {
            $key = $base.OpenSubKey($relative, $false)
            if ($null -eq $key) { throw "Registry key does not exist: $Path" }
        } else {
            $key = $base
        }
        return $key.GetAccessControl()
    } finally {
        if ($null -ne $key -and -not [object]::ReferenceEquals($key, $base)) { $key.Dispose() }
        $base.Dispose()
    }
}
function Assert-RegistrySafe([string]$Path, [switch]$Ancestor) {
    $acl = Get-RegistryAcl -Path $Path
    $trusted = @('S-1-5-18', 'S-1-5-32-544', 'S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464')
    if ($acl.GetOwner([Security.Principal.SecurityIdentifier]).Value -notin $trusted) {
        throw "Registry ACL rejected: scope=$(if ($Ancestor) { 'ancestor' } else { 'target' }); class=untrusted-owner"
    }
    $writeMask = if ($Ancestor) { [long]0x100D0020 } else { [long]0x500D0026 }
    foreach ($entry in $acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])) {
        if ($entry.AccessControlType -ne [Security.AccessControl.AccessControlType]::Allow -or
            ($entry.PropagationFlags -band [Security.AccessControl.PropagationFlags]::InheritOnly)) { continue }
        $sid = $entry.IdentityReference.Value
        $rights = [long][BitConverter]::ToUInt32([BitConverter]::GetBytes([int]$entry.RegistryRights), 0)
        $affected = $rights -band $writeMask
        if ($sid -notin $trusted -and $affected -ne 0) {
            $principalClass = switch ($sid) {
                'S-1-1-0' { 'everyone'; break }
                'S-1-5-11' { 'authenticated-users'; break }
                'S-1-5-32-545' { 'users'; break }
                default { 'other-principal' }
            }
            throw ('Registry ACL rejected: scope={0}; class={1}; rights=0x{2:X8}; affected=0x{3:X8}' -f `
                $(if ($Ancestor) { 'ancestor' } else { 'target' }), $principalClass, $rights, $affected)
        }
    }
}
function Assert-RegistryAncestors {
    $path = $registryParent
    while ($path) {
        Assert-RegistrySafe -Path $path -Ancestor
        if ($path -eq 'HKLM:\') { break }
        $parent = $path -replace '\\[^\\]+$', ''
        if ($parent -eq 'HKLM:') { $parent = 'HKLM:\' }
        if ($parent -eq $path) { break }
        $path = $parent
    }
}
function Get-RegistrationPending {
    Assert-RegistryAncestors
    $key = Get-Item -LiteralPath $registryPath -ErrorAction Stop
    Assert-RegistrySafe -Path $registryPath
    if (@($key.GetSubKeyNames()).Count -ne 0) { throw 'Uninstall registration contains unknown subkeys; preserve it.' }
    $allowed = @('DisplayName', 'Publisher', 'UninstallString', 'QuietUninstallString',
        'OzeroOwner', 'OzeroPendingRemoval', 'NoModify', 'NoRepair')
    $actual = @($key.GetValueNames())
    if ($actual.Count -ne $allowed.Count -or @($actual | Where-Object { $_ -cnotin $allowed }).Count) {
        throw 'Uninstall registration contains unknown values; preserve it.'
    }
    foreach ($name in $allowed) {
        $kind = if ($name -in @('OzeroPendingRemoval', 'NoModify', 'NoRepair')) { 'DWord' } else { 'String' }
        if ($key.GetValueKind($name).ToString() -cne $kind) {
            throw 'Uninstall registration contains an unexpected value type; preserve it.'
        }
    }
    $pending = $key.GetValue('OzeroPendingRemoval')
    if ($key.GetValue('DisplayName') -cne 'OzeroService' -or $key.GetValue('Publisher') -cne 'Ozero' -or
        $key.GetValue('OzeroOwner') -cne 'ozero-bootstrap-v1' -or
        $key.GetValue('UninstallString') -cne $uninstallCommand -or
        $key.GetValue('QuietUninstallString') -cne $uninstallCommand -or
        $pending -notin @(0, 1) -or
        $key.GetValue('NoModify') -ne 1 -or $key.GetValue('NoRepair') -ne 1) {
        throw 'Uninstall registration does not match this installation; preserve it.'
    }
    return $pending
}
function Assert-Registration([int]$ExpectedPending) {
    if ((Get-RegistrationPending) -ne $ExpectedPending) {
        throw 'Uninstall registration does not match this installation; preserve it.'
    }
}
function New-Registration {
    Assert-RegistryAncestors
    if (Test-Path -LiteralPath $registryPath) { throw 'An uninstall registration already exists; preserve it.' }
    New-Item -Path $registryPath -ErrorAction Stop | Out-Null
    try {
        # Do not write values until the new key's owner and access are checked.
        Assert-RegistrySafe -Path $registryPath
        foreach ($pair in @(
            @('DisplayName', 'OzeroService'), @('Publisher', 'Ozero'),
            @('UninstallString', $uninstallCommand), @('QuietUninstallString', $uninstallCommand),
            @('OzeroOwner', 'ozero-bootstrap-v1')
        )) { New-ItemProperty -LiteralPath $registryPath -Name $pair[0] -Value $pair[1] -PropertyType String -ErrorAction Stop | Out-Null }
        foreach ($pair in @(@('OzeroPendingRemoval', 0), @('NoModify', 1), @('NoRepair', 1))) {
            New-ItemProperty -LiteralPath $registryPath -Name $pair[0] -Value $pair[1] -PropertyType DWord -ErrorAction Stop | Out-Null
        }
        Assert-Registration 0
    } catch {
        $failure = $_
        try {
            Assert-RegistrySafe -Path $registryPath
            $key = Get-Item -LiteralPath $registryPath -ErrorAction Stop
            $allowed = @('DisplayName', 'Publisher', 'UninstallString', 'QuietUninstallString',
                'OzeroOwner', 'OzeroPendingRemoval', 'NoModify', 'NoRepair')
            if (@($key.GetSubKeyNames()).Count -or @($key.GetValueNames() | Where-Object { $_ -notin $allowed }).Count) {
                throw 'The incomplete uninstall registration contains unknown data.'
            }
            Remove-Item -LiteralPath $registryPath -ErrorAction Stop
        } catch {
            throw "Could not safely remove an incomplete uninstall registration; preserve it. $($_.Exception.Message)"
        }
        throw $failure
    }
}
function Remove-Registration([int]$ExpectedPending) {
    Assert-Registration $ExpectedPending
    Remove-Item -LiteralPath $registryPath -ErrorAction Stop
}
# This state lives in the protected setup tree, never in an untrusted registry
# key. An unavailable Apps & Features registration cannot control the service.
function Get-RegistrationState([string]$Root) {
    $state = [IO.File]::ReadAllText((Join-Path $Root 'registration-state.txt'))
    if ($state -cnotin @('registered:0', 'registered:1', 'unregistered:0', 'unregistered:1')) {
        throw 'Installed setup registration state is invalid; preserve it.'
    }
    return $state
}
# Both markers are fixed-width ASCII. Never truncate the only protected
# registration record when advancing its last byte, including on a retry.
function Set-RemovalPending([string]$RegistrationState) {
    $path = Join-Path $setupRoot 'registration-state.txt'
    $stream = [IO.File]::Open($path, [IO.FileMode]::Open, [IO.FileAccess]::ReadWrite, [IO.FileShare]::None)
    try {
        $expected = [Text.Encoding]::ASCII.GetBytes($RegistrationState)
        if ($stream.Length -ne $expected.Length) { throw 'Registration state length changed during removal.' }
        foreach ($byte in $expected) {
            if ($stream.ReadByte() -ne $byte) { throw 'Registration state changed during removal.' }
        }
        $stream.Position = $stream.Length - 1
        $stream.WriteByte([byte][char]'1')
        $stream.Flush($true)
    } finally { $stream.Dispose() }
}

# The caller has already verified the protected setup tree and pinned release.
# Only uninstall can reconcile a committed registry marker with an old state file.
function Complete-PendingRemoval([string]$RegistrationState) {
    switch -CaseSensitive ($RegistrationState) {
        'registered:0' { if ((Get-RegistrationPending) -eq 0) { return $false } }
        'registered:1' { Assert-Registration 1 }
        'unregistered:0' { return $false }
        'unregistered:1' { }
        default { throw 'Invalid removal state.' }
    }
    # A wildcard permits an empty result without suppressing lookup errors.
    $service = Get-Service -Name 'OzeroNetworkBroker*' -ErrorAction Stop |
        Where-Object { $_.Name -eq 'OzeroNetworkBroker' }
    if ($service -or (Test-Path -LiteralPath $runtimeRoot -ErrorAction Stop)) {
        throw 'Removal was interrupted while the service or runtime remains; preserve it for administrator repair.'
    }
    if ($RegistrationState -eq 'registered:0') { Set-RemovalPending $RegistrationState }
    return $true
}
function Assert-InstalledFiles([string]$Root, [switch]$ExpectedRelease) {
    Assert-OzeroSafeTree -Root $Root
    $items = @(Get-ChildItem -LiteralPath $Root -Force -ErrorAction Stop)
    if ($items.Count -ne $installedNames.Count) { throw 'Installed setup contains unknown or missing files; preserve it.' }
    foreach ($item in $items) {
        if ($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -or $item.Name -notin $installedNames) {
            throw 'Installed setup contains unknown or redirected files; preserve it.'
        }
        if ($item.Name -eq 'registration-state.txt') {
            $null = Get-RegistrationState $Root
            continue
        }
        Assert-Publisher $item.FullName
        if ($ExpectedRelease) {
            $expected = switch ($item.Name) {
                'Ozero-Service-Setup.exe' { $ExpectedBootstrapperSha256 }
                'Invoke-ServiceBootstrap.ps1' { $ExpectedScriptSha256 }
                'uninstall-network-service.ps1' { $ExpectedUninstallSha256 }
                'NetworkServicePackage.psm1' { $ExpectedModuleSha256 }
            }
            if ((Get-FileHash -Algorithm SHA256 -LiteralPath $item.FullName).Hash -ne $expected) {
                throw 'Installed setup content does not match its signed release.'
            }
        }
    }
}
function Copy-ReleaseFile([string]$From, [string]$To, [long]$Limit) {
    $item = Get-Item -LiteralPath $From -Force -ErrorAction Stop
    if ($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw 'Invalid signed component.' }
    $input = [IO.File]::Open($item.FullName, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::Read)
    try {
        if ($input.Length -gt $Limit) { throw 'Signed component exceeds its size limit.' }
        $output = [IO.File]::Open($To, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try { $input.CopyTo($output) } finally { $output.Dispose() }
    } finally { $input.Dispose() }
    Assert-Publisher $To
}
function Remove-OwnedSetup([string]$Root, [switch]$AllowPartial) {
    Assert-OzeroSafeTree -Root $Root
    $items = @(Get-ChildItem -LiteralPath $Root -Force -ErrorAction Stop)
    if (-not $AllowPartial) { Assert-InstalledFiles $Root }
    foreach ($item in $items) {
        if ($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -or $item.Name -notin $installedNames) {
            throw 'Setup cleanup found an unknown or redirected file; preserve it.'
        }
    }
    foreach ($item in $items) { Remove-Item -LiteralPath $item.FullName -Force -ErrorAction Stop }
    Remove-Item -LiteralPath $Root -Force -ErrorAction Stop
}
function New-StagedSetup([string]$Payload, [string]$RegistrationState) {
    if ((Test-Path -LiteralPath $stagedRoot) -or (Test-Path -LiteralPath $backupRoot)) {
        throw 'A previous setup staging or backup directory exists; preserve it and inspect the previous operation.'
    }
    Assert-OzeroSafeAncestors -Path $stagedRoot
    New-Item -ItemType Directory -Path $stagedRoot -ErrorAction Stop | Out-Null
    $secured = $false
    try {
        Set-OzeroInstallAcl -InstallDirectory $stagedRoot
        $secured = $true
        $targetExe = Join-Path $stagedRoot 'Ozero-Service-Setup.exe'
        Copy-ReleaseFile -From $Executable -To $targetExe -Limit 100MB
        if ((Get-FileHash -Algorithm SHA256 -LiteralPath $targetExe).Hash -ne $ExpectedBootstrapperSha256) {
            throw 'The signed bootstrapper changed during staging.'
        }
        Copy-ReleaseFile -From $PSCommandPath -To (Join-Path $stagedRoot 'Invoke-ServiceBootstrap.ps1') -Limit 1MB
        foreach ($name in @('uninstall-network-service.ps1', 'NetworkServicePackage.psm1')) {
            Copy-ReleaseFile -From (Join-Path $Payload $name) -To (Join-Path $stagedRoot $name) -Limit 1MB
        }
        if ($RegistrationState -cnotin @('registered:0', 'unregistered:0')) { throw 'Invalid initial registration state.' }
        [IO.File]::WriteAllText((Join-Path $stagedRoot 'registration-state.txt'), $RegistrationState, [Text.Encoding]::ASCII)
        Assert-InstalledFiles -Root $stagedRoot -ExpectedRelease
    } catch {
        if ($secured -and (Test-Path -LiteralPath $stagedRoot)) {
            try { Remove-OwnedSetup -Root $stagedRoot -AllowPartial } catch {
                throw "Could not safely clean setup staging; preserve '$stagedRoot'. $($_.Exception.Message)"
            }
        }
        throw
    }
}

$protected = Assert-ProtectedWorkspace $Workspace
if ((Split-Path -Parent $PSCommandPath) -ne $protected) { throw 'Bootstrap script is outside its protected workspace.' }
$bootstrapStagePath = Join-Path $protected 'bootstrap-stage.txt'
function Set-BootstrapStage([ValidateSet(
        'powershell-started', 'publisher-validated', 'payload-copied', 'payload-verified',
        'install-prepared', 'service-install-started', 'service-install-complete',
        'update-started', 'update-complete', 'uninstall-started', 'uninstall-complete',
        'unregister-complete'
    )][string]$Stage) {
    [IO.File]::WriteAllText($bootstrapStagePath, $Stage, [Text.Encoding]::ASCII)
}
Set-BootstrapStage 'powershell-started'
Assert-Publisher $PSCommandPath
$sourceRoot = Get-Item -LiteralPath $Source -Force -ErrorAction Stop
if (-not $sourceRoot.PSIsContainer -or ($sourceRoot.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    throw 'Installer source root is not a real directory.'
}
$sourcePath = [IO.Path]::GetFullPath($sourceRoot.FullName).TrimEnd([char]'\', [char]'/')
$exePath = [IO.Path]::GetFullPath($Executable)
if (-not [string]::Equals((Split-Path -Parent $exePath).TrimEnd([char]'\', [char]'/'), $sourcePath, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'The running bootstrapper is outside its source directory.'
}
Assert-Publisher $exePath
if ((Get-FileHash -Algorithm SHA256 -LiteralPath $exePath).Hash -ne $ExpectedBootstrapperSha256) {
    throw 'The running bootstrapper changed after verification.'
}
Set-BootstrapStage 'publisher-validated'
$installedSource = [string]::Equals($sourcePath, $setupRoot.TrimEnd([char]'\', [char]'/'), [StringComparison]::OrdinalIgnoreCase)
if ($Action -in @('uninstall', 'unregister') -and -not $installedSource) {
    throw 'Remove Ozero using the installed setup executable; the download folder is not a trusted uninstall location.'
}
if ($Action -in @('install', 'update') -and $installedSource) {
    throw 'Use the new signed download to install or update; do not replace the running installed bootstrapper.'
}
$payload = Join-Path $protected ('payload-' + $Action)
if (Test-Path -LiteralPath $payload) { throw 'Installer payload destination already exists.' }
New-Item -ItemType Directory -Path $payload -ErrorAction Stop | Out-Null
$names = if ($Action -in @('uninstall', 'unregister')) {
    @('uninstall-network-service.ps1', 'NetworkServicePackage.psm1')
} else {
    @('install-network-service.ps1', 'update-network-service.ps1', 'uninstall-network-service.ps1', 'NetworkServicePackage.psm1')
}
foreach ($name in $names) {
    $destination = Join-Path $payload $name
    Copy-ReleaseFile -From (Join-Path $sourceRoot.FullName $name) -To $destination -Limit 1MB
    $expected = switch ($name) {
        'install-network-service.ps1' { $ExpectedInstallSha256 }
        'update-network-service.ps1' { $ExpectedUpdateSha256 }
        'uninstall-network-service.ps1' { $ExpectedUninstallSha256 }
        'NetworkServicePackage.psm1' { $ExpectedModuleSha256 }
    }
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $destination).Hash -ne $expected) {
        throw "Installer component does not match the signed release: $name"
    }
}
Set-BootstrapStage 'payload-copied'
Import-Module (Join-Path $payload 'NetworkServicePackage.psm1') -Force
Assert-OzeroProtectedParent -Path $env:ProgramFiles
if ($Action -in @('install', 'update')) {
    Copy-VerifiedInput -From (Join-Path $sourceRoot.FullName 'package') -To (Join-Path $payload 'package')
    Test-OzeroPackage -Root (Join-Path $payload 'package') `
        -ExpectedManifestSha256 $ExpectedPackageManifestSha256 -ExpectedThumbprint $ExpectedThumbprint
    if (Get-OzeroMsiProductCode) {
        throw 'An Ozero MSI registration exists. Preserve it and use Windows Apps and Features or its original installer.'
    }
}
Set-BootstrapStage 'payload-verified'
switch ($Action) {
    'install' {
        if ((Test-Path -LiteralPath $setupRoot) -or (Test-Path -LiteralPath $registryPath)) {
            throw 'An installed or pending Ozero service setup already exists; preserve it and inspect or restart Windows.'
        }
        if ((Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or (Test-Path -LiteralPath $runtimeRoot)) {
            throw 'An Ozero service or standalone runtime already exists; preserve it and inspect the existing installation.'
        }
        $registrationState = 'registered:0'
        try { Assert-RegistryAncestors } catch {
            if (-not $_.Exception.Message.StartsWith('Registry ACL rejected:', [StringComparison]::Ordinal)) { throw }
            $registrationState = 'unregistered:0'
            [IO.File]::WriteAllText((Join-Path $protected 'registration-status.txt'),
                'unavailable', [Text.Encoding]::ASCII)
        }
        Set-BootstrapStage 'install-prepared'
        New-StagedSetup -Payload $payload -RegistrationState $registrationState
        $moved = $false; $registered = $false
        try {
            # Directory.Move fails if the destination appears concurrently;
            # Move-Item could instead nest this tree inside that directory.
            [IO.Directory]::Move($stagedRoot, $setupRoot)
            $moved = $true
            if ($registrationState -eq 'registered:0') {
                New-Registration
                $registered = $true
            }
            Set-BootstrapStage 'service-install-started'
            & (Join-Path $payload 'install-network-service.ps1') `
                -ExpectedThumbprint $ExpectedThumbprint -ExpectedPackageManifestSha256 $ExpectedPackageManifestSha256 -Standalone
            Set-BootstrapStage 'service-install-complete'
        } catch {
            $failure = $_
            # If the underlying installer preserved a service or runtime after
            # a failed rollback, retain its removal path and registration too.
            if (($registrationState -eq 'registered:0' -and (Test-Path -LiteralPath $registryPath) -and -not $registered) -or
                (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or
                (Test-Path -LiteralPath $runtimeRoot)) {
                throw "Installation failed; setup and registration were preserved for recovery. $($failure.Exception.Message)"
            }
            if ($registered) { Remove-Registration 0 }
            if ($moved) { Remove-OwnedSetup $setupRoot }
            if (Test-Path -LiteralPath $stagedRoot) { Remove-OwnedSetup -Root $stagedRoot -AllowPartial }
            throw $failure
        }
    }
    'update' {
        Set-BootstrapStage 'update-started'
        Assert-InstalledFiles $setupRoot
        $registrationState = Get-RegistrationState $setupRoot
        if ($registrationState -eq 'registered:0') { Assert-Registration 0 }
        elseif ($registrationState -ne 'unregistered:0') { throw 'Removal is pending; preserve the installation.' }
        # Record and verify the old runtime before moving the uninstall setup.
        # It is also the evidence that the underlying updater actually restored
        # the old version if it reports a failure.
        Assert-OzeroSafeTree -Root $runtimeRoot
        $oldManifestHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $runtimeRoot 'package.sha256')).Hash
        Test-OzeroPackage -Root $runtimeRoot -ExpectedManifestSha256 $oldManifestHash -ExpectedThumbprint $ExpectedThumbprint
        New-StagedSetup -Payload $payload -RegistrationState $registrationState
        $oldMoved = $false; $newMoved = $false
        try {
            [IO.Directory]::Move($setupRoot, $backupRoot)
            $oldMoved = $true
            [IO.Directory]::Move($stagedRoot, $setupRoot)
            $newMoved = $true
            & (Join-Path $payload 'update-network-service.ps1') `
                -ExpectedThumbprint $ExpectedThumbprint -ExpectedPackageManifestSha256 $ExpectedPackageManifestSha256 -KeepBackup -Standalone
        } catch {
            $failure = $_
            if ($oldMoved) {
                $restored = $false
                try {
                    Assert-OzeroSafeTree -Root $runtimeRoot
                    Test-OzeroPackage -Root $runtimeRoot -ExpectedManifestSha256 $oldManifestHash -ExpectedThumbprint $ExpectedThumbprint
                    $restored = $true
                } catch { $restored = $false }
                if (-not $restored) {
                    throw "Update rollback did not restore the old runtime; preserve both setup trees and runtime backups for repair. $($failure.Exception.Message)"
                }
            }
            if ($newMoved) { Remove-OwnedSetup $setupRoot }
            if ($oldMoved) { [IO.Directory]::Move($backupRoot, $setupRoot) }
            if (Test-Path -LiteralPath $stagedRoot) { Remove-OwnedSetup -Root $stagedRoot -AllowPartial }
            throw $failure
        }
        Set-BootstrapStage 'update-complete'
        # The service and new setup are committed. A cleanup failure preserves
        # whichever backup remains; it must not roll back only one of them.
        try {
            $applicationBackup = Join-Path $env:ProgramFiles 'OzeroServiceApp.update-backup'
            Assert-OzeroSafeTree -Root $applicationBackup
            Test-OzeroPackage -Root $applicationBackup -ExpectedManifestSha256 $oldManifestHash -ExpectedThumbprint $ExpectedThumbprint
            Remove-Item -LiteralPath $applicationBackup -Recurse -Force -ErrorAction Stop
            Remove-OwnedSetup $backupRoot
        } catch {
            throw "Update is running with the new setup, but backup cleanup failed; preserve remaining backups. $($_.Exception.Message)"
        }
    }
    'uninstall' {
        Set-BootstrapStage 'uninstall-started'
        Assert-InstalledFiles -Root $setupRoot -ExpectedRelease
        foreach ($path in @($stagedRoot, $backupRoot, ($runtimeRoot + '.update-staged'), ($runtimeRoot + '.update-backup'))) {
            if (Test-Path -LiteralPath $path) { throw "A previous update left recovery data; preserve it before uninstalling: $path" }
        }
        $registrationState = Get-RegistrationState $setupRoot
        if (Complete-PendingRemoval $registrationState) {
            Set-BootstrapStage 'uninstall-complete'
            return
        }
        & (Join-Path $payload 'uninstall-network-service.ps1') -ExpectedThumbprint $ExpectedThumbprint -Standalone
        # MoveFileEx is performed by the native EXE after this process exits.
        # A pending marker prevents another update if any scheduling fails.
        if ($registrationState -eq 'registered:0') {
            Set-ItemProperty -LiteralPath $registryPath -Name 'OzeroPendingRemoval' -Value 1 -ErrorAction Stop
            Assert-Registration 1
        }
        Set-RemovalPending $registrationState
        Set-BootstrapStage 'uninstall-complete'
    }
    'unregister' {
        Assert-InstalledFiles -Root $setupRoot -ExpectedRelease
        $registrationState = Get-RegistrationState $setupRoot
        if ($registrationState -eq 'registered:1') { Remove-Registration 1 }
        elseif ($registrationState -ne 'unregistered:1') { throw 'Removal is not pending; preserve the installation.' }
        Set-BootstrapStage 'unregister-complete'
    }
}
