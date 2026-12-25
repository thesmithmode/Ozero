param([Parameter(Mandatory = $true)][string]$Parent, [Parameter(Mandatory = $true)][string]$InstallParent)
$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'NetworkServicePackage.psm1') -Force

# The caller supplies a private CI directory. Never reuse or delete another tree.
$parentItem = Get-Item -LiteralPath $Parent -Force -ErrorAction Stop
if (-not $parentItem.PSIsContainer -or ($parentItem.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    throw 'ACL smoke parent must be a real directory.'
}
$root = Join-Path $parentItem.FullName ('ozero-acl-smoke-' + [Guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $root) { throw 'ACL smoke directory already exists.' }
New-Item -ItemType Directory -Path $root -ErrorAction Stop | Out-Null
try {
    # Exercise fresh roots with their real inherited ACLs before constructing
    # adversarial fixtures. This catches an installer that only handles a
    # directory whose owner or ACL was prearranged by the test.
    $freshData = Join-Path $root 'fresh-data\NetworkService'
    Set-OzeroServiceDataAcl -DataDirectory $freshData
    Assert-OzeroSafeTree -Root (Split-Path -Parent $freshData)
    $freshInstall = Join-Path $InstallParent ('ozero-acl-smoke-' + [Guid]::NewGuid().ToString('N'))
    if (Test-Path -LiteralPath $freshInstall) { throw 'Fresh installation fixture already exists.' }
    New-Item -ItemType Directory -Path $freshInstall -ErrorAction Stop | Out-Null
    try {
        Set-Content -LiteralPath (Join-Path $freshInstall 'app.jar') -Value 'test' -Encoding ascii
        Set-OzeroInstallAcl -InstallDirectory $freshInstall
        Assert-OzeroSafeTree -Root $freshInstall
    } finally { Remove-Item -LiteralPath $freshInstall -Recurse -Force -ErrorAction Stop }
    & icacls.exe $root /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)(F)' '*S-1-5-32-544:(OI)(CI)(F)' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not secure the ACL smoke root.' }
    & icacls.exe $root /setowner '*S-1-5-32-544' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not set the ACL smoke root owner.' }

    $nested = Join-Path $root 'nested'
    $file = Join-Path $nested 'app.jar'
    New-Item -ItemType Directory -Path $nested -ErrorAction Stop | Out-Null
    Set-Content -LiteralPath $file -Value 'test' -Encoding ascii
    foreach ($path in @($root, $nested, $file)) {
        & icacls.exe $path /inheritance:r /grant:r '*S-1-5-18:(F)' '*S-1-5-32-544:(F)' | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Could not configure the ACL smoke fixture.' }
        & icacls.exe $path /setowner '*S-1-5-32-544' | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Could not configure the ACL smoke owner.' }
    }
    Assert-OzeroSafeTree -Root $root

    $users = [Security.Principal.SecurityIdentifier]::new('S-1-5-32-545')
    $modify = [Security.AccessControl.FileSystemAccessRule]::new(
        $users, [Security.AccessControl.FileSystemRights]::Modify, [Security.AccessControl.AccessControlType]::Allow
    )
    $acl = Get-Acl -LiteralPath $file
    $acl.AddAccessRule($modify)
    Set-Acl -LiteralPath $file -AclObject $acl
    $rejected = $false
    try { Assert-OzeroSafeTree -Root $root } catch {
        $rejected = $_.Exception.Message -match 'Untrusted write access'
    }
    if (-not $rejected) { throw 'A nested user-writable runtime file was accepted.' }
    $acl.RemoveAccessRuleAll($modify)
    Set-Acl -LiteralPath $file -AclObject $acl
    Assert-OzeroSafeTree -Root $root

    # A principal need not have a resolvable account name. Its rights still count.
    $unknown = [Security.Principal.SecurityIdentifier]::new('S-1-5-21-123456789-987654321-123456789-4242')
    $readOnly = [Security.AccessControl.FileSystemAccessRule]::new(
        $unknown, [Security.AccessControl.FileSystemRights]::Read, [Security.AccessControl.AccessControlType]::Allow
    )
    $acl.AddAccessRule($readOnly)
    Set-Acl -LiteralPath $file -AclObject $acl
    Assert-OzeroSafeTree -Root $root
    $write = [Security.AccessControl.FileSystemAccessRule]::new(
        $unknown, [Security.AccessControl.FileSystemRights]::Write, [Security.AccessControl.AccessControlType]::Allow
    )
    $acl.AddAccessRule($write)
    Set-Acl -LiteralPath $file -AclObject $acl
    $rejected = $false
    try { Assert-OzeroSafeTree -Root $root } catch {
        $rejected = $_.Exception.Message.Contains("Untrusted write access granted to $($unknown.Value)")
    }
    if (-not $rejected) { throw 'An unresolved principal with write access was accepted.' }
    $acl.RemoveAccessRuleAll($write)
    Set-Acl -LiteralPath $file -AclObject $acl
    Assert-OzeroSafeTree -Root $root

    $link = Join-Path $root 'junction'
    New-Item -ItemType SymbolicLink -Path $link -Target $nested -ErrorAction Stop | Out-Null
    $rejected = $false
    try { Assert-OzeroSafeTree -Root $root } catch {
        $rejected = $_.Exception.Message -match 'Untrusted reparse point'
    }
    if (-not $rejected) { throw 'A reparse point in the runtime tree was accepted.' }
    Remove-Item -LiteralPath $link -Force
} finally {
    Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction Stop
}
