# Exercises the signed bootstrapper's fail-closed registry and cleanup policy
# without touching Windows services, the registry, or any application files.
$ErrorActionPreference = 'Stop'
$path = Join-Path $PSScriptRoot '../../windows/Invoke-ServiceBootstrap.ps1'
$tokens = $null; $errors = $null
$ast = [Management.Automation.Language.Parser]::ParseFile((Resolve-Path $path).Path, [ref]$tokens, [ref]$errors)
if ($errors.Count) { throw $errors[0] }
foreach ($name in @('Get-RegistryKeyRelativePath', 'Assert-RegistrySafe', 'Get-RegistrationPending',
        'Assert-Registration', 'Complete-PendingRemoval', 'Remove-OwnedSetup')) {
    $function = $ast.Find({ param($node) $node -is [Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq $name }, $true)
    if (-not $function) { throw "Missing function $name" }
    Invoke-Expression $function.Extent.Text
}
function Expect-Failure([string]$Pattern, [scriptblock]$Block) {
    try { & $Block } catch {
        if ($_.Exception.Message -notmatch $Pattern) { throw }
        return
    }
    throw "Expected failure: $Pattern"
}
if ((Get-RegistryKeyRelativePath 'HKLM:\') -cne '' -or
    (Get-RegistryKeyRelativePath 'HKLM:\SOFTWARE\Ozero') -cne 'SOFTWARE\Ozero') {
    throw 'Registry ACL path did not produce the exact read-only subkey name.'
}
Expect-Failure 'outside the local machine hive' { Get-RegistryKeyRelativePath 'Registry::HKEY_LOCAL_MACHINE\SOFTWARE' }
$global:owner = 'S-1-5-18'
$global:rules = @()
function Get-Acl {
    param($LiteralPath)
    $acl = [pscustomobject]@{ Rules = $global:rules }
    $acl | Add-Member ScriptMethod GetAccessRules {
        param($explicit, $inherited, $targetType)
        if (-not $explicit -or -not $inherited -or $targetType -ne [Security.Principal.SecurityIdentifier]) {
            throw 'Expected explicit and inherited rules as SIDs'
        }
        $this.Rules
    }
    $acl | Add-Member ScriptMethod GetOwner { [pscustomobject]@{ Value = $global:owner } }
    return $acl
}
function Get-RegistryAcl {
    param($Path)
    Get-Acl -LiteralPath $Path
}
function New-TestRule([string]$Sid, [int]$Rights, [bool]$InheritOnly = $false) {
    $identity = [pscustomobject]@{ Value = $Sid }
    [pscustomobject]@{
        IdentityReference = $identity
        RegistryRights = $Rights
        AccessControlType = [Security.AccessControl.AccessControlType]::Allow
        PropagationFlags = if ($InheritOnly) { [Security.AccessControl.PropagationFlags]::InheritOnly } else { [Security.AccessControl.PropagationFlags]::None }
    }
}
Assert-RegistrySafe 'fixture'
$global:owner = 'S-1-5-21-123-456-789-1001'
Expect-Failure 'class=untrusted-owner' { Assert-RegistrySafe 'fixture' }
$global:owner = 'S-1-5-18'
$global:rules = @(New-TestRule 'S-1-5-32-545' 2)
Expect-Failure 'class=users; rights=0x00000002; affected=0x00000002' { Assert-RegistrySafe 'fixture' }
Assert-RegistrySafe 'fixture' -Ancestor
$global:rules = @(New-TestRule 'S-1-5-32-545' 32)
Expect-Failure 'class=users; rights=0x00000020; affected=0x00000020' { Assert-RegistrySafe 'fixture' -Ancestor }
$global:rules = @(New-TestRule 'S-1-5-32-545' 32)
Expect-Failure 'class=users; rights=0x00000020; affected=0x00000020' { Assert-RegistrySafe 'fixture' }
$global:rules = @(New-TestRule 'S-1-5-32-545' 2 $true)
Assert-RegistrySafe 'fixture'
$global:rules = @()

$registryPath = 'fixture-registration'
$uninstallCommand = '"C:\Program Files\OzeroServiceSetup\Ozero-Service-Setup.exe" --uninstall'
$global:values = @{
    DisplayName = 'OzeroService'; Publisher = 'Ozero'; UninstallString = $uninstallCommand
    QuietUninstallString = $uninstallCommand; OzeroOwner = 'ozero-bootstrap-v1'; OzeroPendingRemoval = 0
    NoModify = 1; NoRepair = 1
}
$global:subkeys = @()
function Assert-RegistryAncestors {}
function Get-Item {
    param($LiteralPath)
    $key = [pscustomobject]@{}
    $key | Add-Member ScriptMethod GetSubKeyNames { $global:subkeys }
    $key | Add-Member ScriptMethod GetValueNames { @($global:values.Keys) }
    $key | Add-Member ScriptMethod GetValue { param($name) $global:values[$name] }
    $key | Add-Member ScriptMethod GetValueKind {
        param($name)
        if ($global:values[$name] -is [int]) { 'DWord' } else { 'String' }
    }
    return $key
}
Assert-Registration 0
$global:values.OzeroPendingRemoval = 1
Expect-Failure 'does not match' { Assert-Registration 0 }
Assert-Registration 1
$global:values.UninstallString = 'foreign.exe'
Expect-Failure 'does not match' { Assert-Registration 1 }
$global:values.UninstallString = $uninstallCommand
$global:values.Unknown = 'preserve'
Expect-Failure 'unknown values' { Assert-Registration 1 }
$global:values.Remove('Unknown')
$global:subkeys = @('foreign')
Expect-Failure 'unknown subkeys' { Assert-Registration 1 }
$global:subkeys = @()

# Simulate a write failure after the registry commit and before the protected
# file advances. Retrying may only complete a known, fully removed installation.
$global:fileState = 'registered:0'
$global:writeBlocked = $true
$global:servicePresent = $false
$global:runtimePresent = $false
$runtimeRoot = 'fixture-runtime'
function Set-RemovalPending {
    param($RegistrationState)
    if ($global:writeBlocked) { throw 'Injected marker write failure' }
    if ($RegistrationState -cne 'registered:0') { throw 'Unexpected marker repair' }
    $global:fileState = 'registered:1'
}
function Get-Service {
    param($Name)
    if ($Name -cne 'OzeroNetworkBroker*') { throw 'Unexpected service lookup' }
    if ($global:servicePresent) { [pscustomobject]@{ Name = 'OzeroNetworkBroker' } }
}
function Test-Path {
    param($LiteralPath)
    if ($LiteralPath -cne $runtimeRoot) { throw 'Unexpected runtime root' }
    return $global:runtimePresent
}
Expect-Failure 'Injected marker write failure' { Complete-PendingRemoval $global:fileState }
$global:writeBlocked = $false
$global:servicePresent = $true
Expect-Failure 'service or runtime remains' { Complete-PendingRemoval $global:fileState }
$global:servicePresent = $false
$global:runtimePresent = $true
Expect-Failure 'service or runtime remains' { Complete-PendingRemoval $global:fileState }
$global:runtimePresent = $false
$global:values.OzeroPendingRemoval = '1'
Expect-Failure 'unexpected value type' { Complete-PendingRemoval $global:fileState }
$global:values.OzeroPendingRemoval = 2
Expect-Failure 'does not match' { Complete-PendingRemoval $global:fileState }
$global:values.OzeroPendingRemoval = 1
$global:values.QuietUninstallString = 'foreign.exe'
Expect-Failure 'does not match' { Complete-PendingRemoval $global:fileState }
$global:values.QuietUninstallString = $uninstallCommand
$global:owner = 'S-1-5-21-123-456-789-1001'
Expect-Failure 'class=untrusted-owner' { Complete-PendingRemoval $global:fileState }
$global:owner = 'S-1-5-18'
if ($global:fileState -cne 'registered:0') { throw 'Invalid retry changed the protected marker.' }
if (-not (Complete-PendingRemoval $global:fileState) -or $global:fileState -cne 'registered:1') {
    throw 'A verified retry failed to reconcile the pending markers.'
}
if (-not (Complete-PendingRemoval $global:fileState)) { throw 'Repeated removal was not idempotent.' }
$global:values.OzeroPendingRemoval = 0
Expect-Failure 'does not match' { Complete-PendingRemoval 'registered:1' }
if (Complete-PendingRemoval 'registered:0') { throw 'Fresh removal skipped service uninstall.' }
if (Complete-PendingRemoval 'unregistered:0') { throw 'Unregistered removal skipped service uninstall.' }
if (-not (Complete-PendingRemoval 'unregistered:1')) { throw 'Pending unregistered removal was not recognized.' }

$installedNames = @('Ozero-Service-Setup.exe', 'Invoke-ServiceBootstrap.ps1', 'uninstall-network-service.ps1', 'NetworkServicePackage.psm1')
$global:removed = [Collections.Generic.List[string]]::new()
$global:items = @()
function Assert-OzeroSafeTree { param($Root) }
function Assert-InstalledFiles { param($Root) }
function Get-ChildItem { param($LiteralPath, [switch]$Force) return $global:items }
function Remove-Item { param($LiteralPath, [switch]$Force) $global:removed.Add($LiteralPath) }
$global:items = @([pscustomobject]@{ Name='unknown.txt'; FullName='fixture/unknown.txt'; PSIsContainer=$false; Attributes=0 })
Expect-Failure 'unknown or redirected' { Remove-OwnedSetup 'fixture' -AllowPartial }
if ($global:removed.Count -ne 0) { throw 'Unknown data was modified' }
$global:items = @([pscustomobject]@{ Name='NetworkServicePackage.psm1'; FullName='fixture/NetworkServicePackage.psm1'; PSIsContainer=$false; Attributes=0 })
Remove-OwnedSetup 'fixture' -AllowPartial
if (($global:removed -join ',') -ne 'fixture/NetworkServicePackage.psm1,fixture') { throw 'Owned cleanup did not remove exact known paths' }
Write-Output 'Bootstrapper policy tests passed'
