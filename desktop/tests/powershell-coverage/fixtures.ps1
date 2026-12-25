function Reset-Fixture {
    $root = Join-Path $sandbox 'files'
    $exe = Join-Path $root 'Ozero/Ozero.exe'
    $global:ozFake = @{
        identity = 'fixture'
        principal = [pscustomobject]@{}
        admin = $true
        ProgramFiles = $root
        ProgramData = Join-Path $sandbox 'data'
        JAVA_HOME = $sandbox
        TEMP = $sandbox
        RUNNER_TEMP = $sandbox
        deadline = [datetime]::UtcNow.AddMinutes(1)
        queries = [Collections.Queue]::new()
        log = [Collections.Generic.List[string]]::new()
        paths = @{}
        manifest = @("$hash  Ozero.exe")
        files = @('Ozero.exe','package.sha256')
        filesByPath = @{}
        pin = $pin
        signatures = [Collections.Generic.List[string]]::new()
        aclPaths = [Collections.Generic.List[string]]::new()
        moduleStatus = 'Valid'
        modulePin = $pin
        is64BitProcess = $true
        registryEntries = @()
        registryError = $false
        installedManifestMissing = $false
        installedSignatureStatus = 'Valid'
        rootAttributes = 0
        aclOwner = 'S-1-5-18'
        aclRules = @()
        aclFailure = $false
        aclRulesByPath = @{}
        safeItems = @{}
        safeChildren = @{}
        installRootAttributes = 0
        stagedRootAttributes = 0
        imports = 0
        serviceQueries = 0
        stopCalls = 0
        transitions = [Collections.Generic.List[string]]::new()
        status = 'Stopped'
        image = '"{0}" --windows-network-service' -f $exe
        serviceStartName = 'LocalSystem'
        servicePathMismatch = $false
        serviceStartNameMismatch = $false
        executable = $exe
        pid = 123
        dump = 'threads'
    }
    $global:ozFake.principal | Add-Member ScriptMethod IsInRole { $global:ozFake.admin }
}
function global:Mock-Get-AuthenticodeSignature($LiteralPath) {
    $f = $global:ozFake
    $f.signatures.Add($LiteralPath)
    if ((Split-Path $LiteralPath -Leaf) -eq 'NetworkServicePackage.psm1') {
        return @{ Status = $f.moduleStatus; SignerCertificate = @{Thumbprint = $f.modulePin} }
    }
    if ($LiteralPath -eq (Join-Path (Join-Path $f.ProgramFiles 'Ozero') 'Ozero.exe')) {
        return @{ Status = $f.installedSignatureStatus; SignerCertificate = @{Thumbprint = $f.pin} }
    }
    @{ Status = 'Valid'; SignerCertificate = @{Thumbprint = $global:ozFake.pin} }
}
function global:Mock-Resolve-Path($LiteralPath) { @{Path = $LiteralPath} }
function global:Mock-Get-Item($LiteralPath,[switch]$Force) {
    if ($global:ozFake.safeItems.ContainsKey($LiteralPath)) { return $global:ozFake.safeItems[$LiteralPath] }
    $attributes = if ((Split-Path $LiteralPath -Leaf) -eq 'Ozero') {
        $global:ozFake.installRootAttributes
    } elseif ((Split-Path $LiteralPath -Leaf) -eq 'Ozero.update-staged') {
        $global:ozFake.stagedRootAttributes
    } else { $global:ozFake.rootAttributes }
    @{Attributes = $attributes}
}
function global:Mock-Get-Acl($LiteralPath) {
    if ($global:ozFake.aclFailure) { throw 'ACL unavailable' }
    $rules = if ($global:ozFake.aclRulesByPath.ContainsKey($LiteralPath)) {
        $global:ozFake.aclRulesByPath[$LiteralPath]
    } else { $global:ozFake.aclRules }
    $acl = [pscustomobject]@{ Rules = $rules }
    $acl | Add-Member ScriptMethod GetAccessRules {
        param($explicit, $inherited, $targetType)
        if (-not $explicit -or -not $inherited -or $targetType -ne [Security.Principal.SecurityIdentifier]) {
            throw 'Expected explicit and inherited rules as SIDs'
        }
        $this.Rules
    }
    $acl | Add-Member ScriptMethod GetOwner { [pscustomobject]@{ Value = $global:ozFake.aclOwner } }
    return $acl
}
function New-TestAclRule([string]$sid, [long]$rights, [string]$kind = 'Allow') {
    $identity = [pscustomobject]@{ Value = $sid }
    return [pscustomobject]@{
        IdentityReference = $identity
        FileSystemRights = $rights
        PropagationFlags = [Security.AccessControl.PropagationFlags]::None
        AccessControlType = [Security.AccessControl.AccessControlType]::$kind
    }
}
function global:Mock-Set-Content($LiteralPath,$Value,$Encoding) {
    $leaf = Split-Path $LiteralPath -Leaf
    $global:ozFake.paths[$leaf] = $true
    $global:ozFake.log.Add("write $leaf")
}
function global:Mock-Test-Path($LiteralPath, $PathType) {
    $leaf = Split-Path $LiteralPath -Leaf
    if ($leaf -eq 'package.sha256') {
        if ($LiteralPath -eq (Join-Path (Join-Path $global:ozFake.ProgramFiles 'Ozero') 'package.sha256')) {
            return !$global:ozFake.installedManifestMissing
        }
        return !$global:ozFake.missing
    }
    return [bool]$global:ozFake.paths[$leaf]
}
function global:Mock-Get-FileHash($Algorithm,$LiteralPath) { @{Hash = 'A' * 64} }
function global:Mock-Get-ChildItem($LiteralPath,[switch]$File,[switch]$Force,[switch]$Recurse) {
    if ($global:ozFake.safeChildren.ContainsKey($LiteralPath)) { return $global:ozFake.safeChildren[$LiteralPath] }
    if ($LiteralPath -like 'Registry::*') {
        if ($global:ozFake.registryError) { throw 'registry access denied' }
        if ($LiteralPath -like '*WOW6432Node*') { return }
        return $global:ozFake.registryEntries
    }
    $files = if ($global:ozFake.filesByPath.ContainsKey($LiteralPath)) {
        $global:ozFake.filesByPath[$LiteralPath]
    } else { $global:ozFake.files }
    foreach ($leaf in $files) {
        @{FullName = Join-Path $LiteralPath $leaf; Attributes = [int]$global:ozFake.attributes}
    }
}
function global:Mock-Get-ItemProperty($LiteralPath) {
    foreach ($entry in $global:ozFake.registryEntries) {
        if ($entry.PSPath -eq $LiteralPath) { return $entry }
    }
    throw 'registry entry not found'
}
function global:Mock-Get-Content($LiteralPath,$Tail,$TotalCount) {
    switch (Split-Path (@($LiteralPath)[0]) -Leaf) {
        "package.sha256" { $global:ozFake.manifest }
        'startup-stage.txt' { if ($global:ozFake.readError) { throw 'read failed' }; 'boot' }
        'service-diagnostics.log' { if ($global:ozFake.readError) { throw 'read failed' }; 'diagnosis' }
        default { $global:ozFake.dump }
    }
}
function global:Mock-New-Item($Path,$ItemType,[switch]$Force) {
    if ($global:ozFake.mkdirError) { throw 'mkdir failed' }
    $global:ozFake.paths[(Split-Path $Path -Leaf)] = $true
}
function global:Mock-CreateProtectedDirectory($Path) {
    if ($global:ozFake.mkdirError) { throw 'mkdir failed' }
    $global:ozFake.paths[(Split-Path $Path -Leaf)] = $true
}
function global:Mock-Copy-Item($Destination,[switch]$Recurse,[switch]$Force) {
    process { $global:ozFake.log.Add("copy $(Split-Path $Destination -Leaf)") }
}
function global:Mock-Move-Item($LiteralPath,$Destination) {
    $from = Split-Path $LiteralPath -Leaf
    $to = Split-Path $Destination -Leaf
    if ($from -eq $global:ozFake.failMove) { throw 'move failed' }
    $global:ozFake.log.Add("move $from $to")
    $global:ozFake.paths[$from] = $false
    $global:ozFake.paths[$to] = $true
}
function global:Mock-Remove-Item($LiteralPath,[switch]$Recurse,[switch]$Force) {
    foreach ($path in $LiteralPath) {
        $leaf = Split-Path $path -Leaf
        $global:ozFake.log.Add("remove $leaf")
        if ($leaf -eq $global:ozFake.failRemove) { throw 'partial cleanup failed' }
        $global:ozFake.paths[$leaf] = $false
    }
}
function global:Mock-sc.exe {
    $f = $global:ozFake
    $f.log.Add($args[0])
    if ($args[0] -eq 'start') { $f.status = 'Running' }
    $global:LASTEXITCODE = if ($args[0] -in $f.fail) { 1 }
        elseif ($args[0] -ne 'query') { 0 }
        elseif ($f.queries.Count) { $f.queries.Dequeue() } else { 1060 }
}
function global:Mock-New-Service($Name,$BinaryPathName,$StartupType,$DisplayName,$ErrorAction) {
    $f = $global:ozFake
    $f.log.Add('create')
    if ('create' -in $f.fail) { throw 'Could not register service.' }
    $f.image = if ($f.servicePathMismatch) { 'C:\wrong\Ozero.exe --windows-network-service' } else { $BinaryPathName }
    $f.serviceStartName = if ($f.serviceStartNameMismatch) { 'NT AUTHORITY\NetworkService' } else { 'LocalSystem' }
    $f.status = 'Stopped'
    [pscustomobject]@{ Name = $Name; BinaryPathName = $BinaryPathName; StartupType = $StartupType; DisplayName = $DisplayName }
}
function global:Mock-icacls.exe {
    $global:ozFake.aclPaths.Add($args[0])
    $global:ozFake.log.Add($args[1])
    $global:LASTEXITCODE = [int]($args[1] -eq $global:ozFake.failAcl)
}
function global:Mock-Start-Sleep { $global:ozFake.log.Add("sleep") }
function global:Mock-Get-Service($Name) {
    $global:ozFake.serviceQueries++
    if (!$global:ozFake.status) { return }
    $service = [pscustomobject]@{Status = $global:ozFake.status}
    $service | Add-Member ScriptMethod WaitForStatus {
        $global:ozFake.transitions.Add("$($args[0])/$($args[1].TotalSeconds)")
        if ($global:ozFake.timeout) { throw 'wait failed' }
        $global:ozFake.status = $args[0]
    }
    $service
}
function global:Mock-Start-Service {
    $global:ozFake.log.Add('restart')
    if ($global:ozFake.executableAfterRestart) { $global:ozFake.executable = $global:ozFake.executableAfterRestart }
    if ($global:ozFake.startError) { throw 'restart failed' }
    if ($global:ozFake.startMakesRunning) { $global:ozFake.status = 'Running' }
}
function global:Mock-Stop-Service {
    $global:ozFake.log.Add('stop')
    $global:ozFake.stopCalls++
    if ($global:ozFake.stopError -or ($global:ozFake.failStopAt -and $global:ozFake.stopCalls -eq $global:ozFake.failStopAt)) {
        $global:ozFake.noSnapshot = $global:ozFake.loseSnapshot
        throw 'stop failed'
    }
}
function global:Mock-Get-CimInstance($ClassName,$Filter) {
    $f = $global:ozFake
    if ($f.noSnapshot) { return }
    if ($ClassName -eq 'Win32_Process') { return @{ExecutablePath = $f.executable} }
    @{Name = 'OzeroNetworkBroker'; State = $f.status; ProcessId = $f.pid; PathName = $f.image; StartName = $f.serviceStartName}
}
function global:Mock-Start-Process {
    if ($global:ozFake.launchError) { throw 'launch failed' }
    $p = [pscustomobject]@{}
    $p | Add-Member ScriptMethod WaitForExit { !$global:ozFake.hung }
    $p | Add-Member ScriptMethod Kill { $global:ozFake.log.Add('kill') }
    $p
}
