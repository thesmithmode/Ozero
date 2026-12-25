param(
    [Parameter(Mandatory = $true)][string]$StagedPackage,
    [Parameter(Mandatory = $true)][string]$ScratchParent,
    [Parameter(Mandatory = $true)][string]$JpackageInstaller
)
$ErrorActionPreference = 'Stop'
$stage = (Resolve-Path -LiteralPath $StagedPackage -ErrorAction Stop).Path
$root = Join-Path $ScratchParent ('ozero-bootstrap-smoke-' + [Guid]::NewGuid().ToString('N'))
$updateRoot = Join-Path $ScratchParent ('ozero-bootstrap-update-' + [Guid]::NewGuid().ToString('N'))
$failureRoot = Join-Path $ScratchParent ('ozero-bootstrap-failure-' + [Guid]::NewGuid().ToString('N'))
$certificatePath = Join-Path $ScratchParent ('ozero-bootstrap-test-' + [Guid]::NewGuid().ToString('N') + '.cer')
$installedRoot = Join-Path $env:ProgramFiles 'OzeroServiceApp'
$msiRoot = Join-Path $env:ProgramFiles 'Ozero'
$installedSetup = Join-Path $env:ProgramFiles 'OzeroServiceSetup'
$installedExe = Join-Path $installedSetup 'Ozero-Service-Setup.exe'
$registration = 'Registry::HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\OzeroServiceSetup'
$registrationStatePath = Join-Path $installedSetup 'registration-state.txt'
$foreignRegistrationCreated = $false
function Get-OzeroMsiProducts {
    $keys = @('HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*',
        'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*')
    @(Get-ItemProperty -Path $keys -ErrorAction Stop | Where-Object {
        $_.DisplayName -eq 'Ozero' -and $_.WindowsInstaller -eq 1 -and
            $_.PSChildName -match '^\{[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}\}$'
    })
}
function Invoke-SetupAndCapture([string]$Executable, [string]$Argument, [int]$ExpectedExitCode, [string]$Operation) {
    $diagnosticId = [Guid]::NewGuid().ToString('N')
    $stdoutPath = Join-Path $ScratchParent ('ozero-bootstrap-' + $diagnosticId + '.out')
    $stderrPath = Join-Path $ScratchParent ('ozero-bootstrap-' + $diagnosticId + '.err')
    try {
        $process = Start-Process -FilePath $Executable -ArgumentList $Argument -Wait -PassThru `
            -RedirectStandardOutput $stdoutPath -RedirectStandardError $stderrPath
        if ($process.ExitCode -ne $ExpectedExitCode) {
            $diagnostics = @(
                (Get-Content -LiteralPath $stderrPath -Tail 40 -ErrorAction SilentlyContinue)
                (Get-Content -LiteralPath $stdoutPath -Tail 40 -ErrorAction SilentlyContinue)
            ) -join "`n"
            if ($diagnostics.Length -gt 8000) { $diagnostics = $diagnostics.Substring(0, 8000) }
            throw "$Operation failed with exit code $($process.ExitCode). Output: $diagnostics"
        }
        return $process
    } finally {
        Remove-Item -LiteralPath $stdoutPath, $stderrPath -Force -ErrorAction SilentlyContinue
    }
}
# Each build shares this PowerShell process. A successful or failed compiler
# invocation must leave its environment unchanged for subsequent releases.
function Invoke-CheckedBootstrapBuild([string]$PackageRoot, [string]$Thumbprint, [bool]$ExpectCompileFailure = $false) {
    $before = [Environment]::GetEnvironmentVariables('Process')
    $failure = $null
    try {
        & (Join-Path $PackageRoot 'Build-ServiceBootstrapper.ps1') -PackageRoot $PackageRoot -PublisherThumbprint $Thumbprint
    } catch { $failure = $_ } finally {
        $after = [Environment]::GetEnvironmentVariables('Process')
        $differentNames = @(
            foreach ($name in (@($before.Keys) + @($after.Keys) | Select-Object -Unique)) {
                if (-not $before.Contains($name) -or -not $after.Contains($name) -or $before[$name] -cne $after[$name]) {
                    # Never print values or untrusted characters from an environment name.
                    if ($name -match '^[A-Za-z_][A-Za-z0-9_()]{0,127}$') { $name }
                    else { '<nonstandard-name>' }
                }
            }
        )
        if ($differentNames.Count) {
            throw ("Bootstrapper build did not restore process environment names: " + ($differentNames -join ', '))
        }
    }
    if ($ExpectCompileFailure) {
        if (-not $failure -or $failure.Exception.Message -notmatch 'Native bootstrapper compilation failed') {
            throw 'The invalid native source did not produce the expected compiler failure.'
        }
    } elseif ($failure) { throw $failure }
}
if ((Test-Path -LiteralPath $installedRoot) -or (Test-Path -LiteralPath $msiRoot) -or
    (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or @(Get-OzeroMsiProducts).Count) {
    throw 'Refusing to run bootstrapper smoke over an existing installation or service.'
}
if ((Test-Path -LiteralPath $root) -or (Test-Path -LiteralPath $updateRoot) -or (Test-Path -LiteralPath $failureRoot) -or
    (Test-Path -LiteralPath $certificatePath) -or
    (Test-Path -LiteralPath $installedSetup) -or (Test-Path -LiteralPath $registration)) {
    throw 'Bootstrapper smoke or installed setup already exists.'
}
New-Item -ItemType Directory -Path $root -ErrorAction Stop | Out-Null
$null = New-Item -ItemType Directory -Path $updateRoot -ErrorAction Stop
$null = New-Item -ItemType Directory -Path $failureRoot -ErrorAction Stop
$thumbprint = $null; $bootstrapper = $null; $primaryFailure = $null; $cleanupFailure = $null; $msiAttempted = $false
$certificateFileCreated = $false
$certificateSubject = 'CN=Ozero Bootstrapper CI ' + [Guid]::NewGuid().ToString('N')
try {
    Get-ChildItem -LiteralPath $stage -Force | Copy-Item -Destination $root -Recurse -Force
    Get-ChildItem -LiteralPath $stage -Force | Copy-Item -Destination $updateRoot -Recurse -Force
    Get-ChildItem -LiteralPath $stage -Force | Copy-Item -Destination $failureRoot -Recurse -Force
    $certificate = New-SelfSignedCertificate -Subject $certificateSubject `
        -CertStoreLocation 'Cert:\LocalMachine\My' -Type CodeSigningCert -KeyAlgorithm RSA -KeyLength 2048 `
        -NotAfter (Get-Date).AddDays(2)
    $thumbprint = $certificate.Thumbprint
    Export-Certificate -Cert $certificate -FilePath $certificatePath | Out-Null
    $certificateFileCreated = $true
    Import-Certificate -FilePath $certificatePath -CertStoreLocation 'Cert:\LocalMachine\Root' | Out-Null
    Import-Certificate -FilePath $certificatePath -CertStoreLocation 'Cert:\LocalMachine\TrustedPublisher' | Out-Null
    # Fail after vcvars has been applied, then build three real releases in the
    # same process. The source fixture is restored even when the check fails.
    $nativeFixture = Join-Path $failureRoot 'OzeroBootstrapper.cpp'
    $nativeBytes = [IO.File]::ReadAllBytes($nativeFixture)
    try {
        [IO.File]::WriteAllText($nativeFixture, '#error forced compiler failure', [Text.Encoding]::ASCII)
        Invoke-CheckedBootstrapBuild $failureRoot $thumbprint $true
    } finally { [IO.File]::WriteAllBytes($nativeFixture, $nativeBytes) }
    Invoke-CheckedBootstrapBuild $root $thumbprint
    $bootstrapper = Join-Path $root 'Ozero-Service-Setup.exe'
    $signature = Get-AuthenticodeSignature -LiteralPath $bootstrapper
    if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Thumbprint -ne $thumbprint) {
        throw 'Bootstrapper is not signed by the CI publisher.'
    }
    $script = Join-Path $root 'Invoke-ServiceBootstrap.ps1'
    $bytes = [IO.File]::ReadAllBytes($script)
    try {
        [IO.File]::AppendAllText($script, "`n# tampered`n")
        $process = Start-Process -FilePath $bootstrapper -ArgumentList '--install' -Wait -PassThru
        if ($process.ExitCode -eq 0 -or (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or
            (Test-Path -LiteralPath $installedRoot)) { throw 'Modified bootstrap script was not rejected before installation.' }
    } finally { [IO.File]::WriteAllBytes($script, $bytes) }
    $manifest = Join-Path $root 'package/package.sha256'
    $bytes = [IO.File]::ReadAllBytes($manifest)
    try {
        [IO.File]::AppendAllText($manifest, "tampered`n")
        $process = Start-Process -FilePath $bootstrapper -ArgumentList '--install' -Wait -PassThru
        if ($process.ExitCode -eq 0 -or (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or
            (Test-Path -LiteralPath $installedRoot)) { throw 'Modified package manifest was not rejected before installation.' }
    } finally { [IO.File]::WriteAllBytes($manifest, $bytes) }
    $uninstaller = Join-Path $root 'uninstall-network-service.ps1'
    $alternate = Join-Path $root 'alternate-signed-fixture.ps1'
    $bytes = [IO.File]::ReadAllBytes($uninstaller)
    try {
        Set-Content -LiteralPath $alternate -Value 'throw "signed alternate fixture"' -Encoding ascii
        $alternateSignature = Set-AuthenticodeSignature -FilePath $alternate -Certificate $certificate -HashAlgorithm SHA256
        if ($alternateSignature.Status -ne 'Valid') { throw 'Could not sign the alternate test fixture.' }
        [IO.File]::WriteAllBytes($uninstaller, [IO.File]::ReadAllBytes($alternate))
        $process = Start-Process -FilePath $bootstrapper -ArgumentList '--install' -Wait -PassThru
        if ($process.ExitCode -eq 0 -or (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or
            (Test-Path -LiteralPath $installedRoot)) { throw 'A different validly signed sidecar was not rejected.' }
    } finally {
        [IO.File]::WriteAllBytes($uninstaller, $bytes)
        Remove-Item -LiteralPath $alternate -Force -ErrorAction SilentlyContinue
    }
    $launcher = Join-Path $root 'package/Ozero.exe'
    $bytes = [IO.File]::ReadAllBytes($launcher)
    try {
        [IO.File]::AppendAllText($launcher, 'tampered')
        $process = Start-Process -FilePath $bootstrapper -ArgumentList '--install' -Wait -PassThru
        if ($process.ExitCode -eq 0 -or (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or
            (Test-Path -LiteralPath $installedRoot)) { throw 'Modified package content was not rejected before installation.' }
    } finally { [IO.File]::WriteAllBytes($launcher, $bytes) }
    $fakeProductCode = '{' + [Guid]::NewGuid().ToString().ToUpperInvariant() + '}'
    $fakeProduct = Join-Path 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall' $fakeProductCode
    if (Test-Path -LiteralPath $fakeProduct) { throw 'MSI ownership fixture unexpectedly exists.' }
    New-Item -Path $fakeProduct -ErrorAction Stop | Out-Null
    try {
        New-ItemProperty -LiteralPath $fakeProduct -Name DisplayName -Value Ozero -PropertyType String | Out-Null
        New-ItemProperty -LiteralPath $fakeProduct -Name WindowsInstaller -Value 1 -PropertyType DWord | Out-Null
        $process = Start-Process -FilePath $bootstrapper -ArgumentList '--install' -Wait -PassThru
        if ($process.ExitCode -eq 0 -or -not (Test-Path -LiteralPath $fakeProduct) -or
            (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or (Test-Path -LiteralPath $installedRoot)) {
            throw 'Bootstrapper did not preserve an existing MSI registration.'
        }
    } finally { Remove-Item -LiteralPath $fakeProduct -ErrorAction Stop }
    # A pre-existing registration must never be adopted or overwritten, even
    # when the parent ACL would otherwise make registration unavailable.
    New-Item -Path $registration -ErrorAction Stop | Out-Null
    try {
        New-ItemProperty -LiteralPath $registration -Name 'FixtureOwner' -Value 'foreign' -PropertyType String | Out-Null
        $blocked = Start-Process -FilePath $bootstrapper -ArgumentList '--install' -Wait -PassThru
        if ($blocked.ExitCode -eq 0 -or (Get-ItemProperty -LiteralPath $registration).FixtureOwner -ne 'foreign' -or
            (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or (Test-Path -LiteralPath $installedRoot)) {
            throw 'A pre-existing foreign registration was not preserved.'
        }
    } finally { Remove-Item -LiteralPath $registration -ErrorAction Stop }
    $diagnosticId = [Guid]::NewGuid().ToString('N')
    $stdoutPath = Join-Path $ScratchParent ('ozero-bootstrap-' + $diagnosticId + '.out')
    $stderrPath = Join-Path $ScratchParent ('ozero-bootstrap-' + $diagnosticId + '.err')
    try {
        $process = Start-Process -FilePath $bootstrapper -ArgumentList '--install' -Wait -PassThru `
            -RedirectStandardOutput $stdoutPath -RedirectStandardError $stderrPath
        if ($process.ExitCode -ne 0) {
            $diagnostics = @(
                (Get-Content -LiteralPath $stderrPath -Tail 40 -ErrorAction SilentlyContinue)
                (Get-Content -LiteralPath $stdoutPath -Tail 40 -ErrorAction SilentlyContinue)
            ) -join "`n"
            if ($diagnostics.Length -gt 8000) { $diagnostics = $diagnostics.Substring(0, 8000) }
            throw "Signed bootstrapper installation failed: $($process.ExitCode). Output: $diagnostics"
        }
        $installationOutput = (Get-Content -LiteralPath $stdoutPath, $stderrPath -ErrorAction SilentlyContinue) -join "`n"
    } finally {
        Remove-Item -LiteralPath $stdoutPath, $stderrPath -Force -ErrorAction SilentlyContinue
    }
    # This must be the very first operation after successful EXE completion.
    $service = Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop
    if ($service.Status -ne 'Running') { throw 'Bootstrapper did not start the network service.' }
    if (-not (Test-Path -LiteralPath (Join-Path $installedRoot 'Ozero.exe') -PathType Leaf)) {
        throw 'Bootstrapper did not install the application launcher.'
    }
    $registrationState = [IO.File]::ReadAllText($registrationStatePath)
    if (-not (Test-Path -LiteralPath $installedExe -PathType Leaf)) { throw 'Installed uninstaller is missing.' }
    if ($registrationState -eq 'registered:0') {
        $entry = Get-ItemProperty -LiteralPath $registration -ErrorAction Stop
        if ($entry.UninstallString -cne ('"{0}" --uninstall' -f $installedExe)) {
            throw 'Installed Apps & Features removal command is incorrect.'
        }
    } elseif ($registrationState -eq 'unregistered:0') {
        if ($installationOutput -notmatch 'Apps & Features registration is unavailable') {
            throw 'Unregistered installation did not explain the unavailable registration.'
        }
        if (Test-Path -LiteralPath $registration) { throw 'Unregistered setup created a registry entry.' }
        # A subsequently created foreign entry must not control or be removed by
        # update/uninstall when the installed state says there is no registration.
        New-Item -Path $registration -ErrorAction Stop | Out-Null
        $foreignRegistrationCreated = $true
        New-ItemProperty -LiteralPath $registration -Name 'FixtureOwner' -Value 'foreign' -PropertyType String | Out-Null
    } else { throw 'Installed registration state is invalid.' }
    # Sign a test-only release whose updater fails after the setup swap. The
    # original service and installed uninstaller must both survive rollback.
    $failureScript = Join-Path $failureRoot 'update-network-service.ps1'
    $failureSource = [IO.File]::ReadAllText($failureScript)
    $tokens = $null; $parseErrors = $null
    $syntax = [Management.Automation.Language.Parser]::ParseInput($failureSource, [ref]$tokens, [ref]$parseErrors)
    if ($parseErrors.Count -or -not $syntax.ParamBlock) { throw 'Could not prepare the update rollback fixture.' }
    $failureSource = $failureSource.Insert($syntax.ParamBlock.Extent.EndOffset, "`r`nthrow 'forced update smoke failure'`r`n")
    [IO.File]::WriteAllText($failureScript, $failureSource, [Text.UTF8Encoding]::new($false))
    Invoke-CheckedBootstrapBuild $failureRoot $thumbprint
    $oldExeHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $installedExe).Hash
    $failedUpdate = Start-Process -FilePath (Join-Path $failureRoot 'Ozero-Service-Setup.exe') -ArgumentList '--update' -Wait -PassThru
    if ($failedUpdate.ExitCode -eq 0 -or (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running' -or
        (Get-FileHash -Algorithm SHA256 -LiteralPath $installedExe).Hash -ne $oldExeHash -or
        (Test-Path -LiteralPath "$installedSetup.old") -or (Test-Path -LiteralPath "$installedSetup.new")) {
        throw 'A failed setup update did not restore the installed removal entry and running service.'
    }
    Invoke-CheckedBootstrapBuild $updateRoot $thumbprint
    $updateExe = Join-Path $updateRoot 'Ozero-Service-Setup.exe'
    $stateBytes = [IO.File]::ReadAllBytes($registrationStatePath)
    try {
        [IO.File]::WriteAllText($registrationStatePath, 'invalid', [Text.Encoding]::ASCII)
        $blockedState = Start-Process -FilePath $updateExe -ArgumentList '--update' -Wait -PassThru
        if ($blockedState.ExitCode -eq 0 -or (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running' -or
            (Get-FileHash -Algorithm SHA256 -LiteralPath $installedExe).Hash -ne $oldExeHash) {
            throw 'An invalid protected registration state was not rejected before update.'
        }
    } finally { [IO.File]::WriteAllBytes($registrationStatePath, $stateBytes) }
    # Missing state must never be interpreted as a legacy registration.
    try {
        Remove-Item -LiteralPath $registrationStatePath -Force -ErrorAction Stop
        $missingState = Start-Process -FilePath $updateExe -ArgumentList '--update' -Wait -PassThru
        if ($missingState.ExitCode -eq 0 -or (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running' -or
            (Get-FileHash -Algorithm SHA256 -LiteralPath $installedExe).Hash -ne $oldExeHash) {
            throw 'A missing registration state was accepted during update.'
        }
        $missingStateRemoval = Start-Process -FilePath $installedExe -ArgumentList '--uninstall' -Wait -PassThru
        if ($missingStateRemoval.ExitCode -eq 0 -or
            (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running' -or
            -not (Test-Path -LiteralPath $installedRoot)) {
            throw 'A missing registration state was accepted during removal.'
        }
    } finally { [IO.File]::WriteAllBytes($registrationStatePath, $stateBytes) }
    $unknownRuntime = Join-Path $installedRoot ('unowned-' + [Guid]::NewGuid().ToString('N') + '.txt')
    if (Test-Path -LiteralPath $unknownRuntime) { throw 'Runtime preservation fixture already exists.' }
    New-Item -ItemType File -Path $unknownRuntime -ErrorAction Stop | Out-Null
    Set-Content -LiteralPath $unknownRuntime -Value 'preserve me' -Encoding ascii -ErrorAction Stop
    try {
        $blocked = Start-Process -FilePath $updateExe -ArgumentList '--update' -Wait -PassThru
        if ($blocked.ExitCode -eq 0 -or -not (Test-Path -LiteralPath $unknownRuntime) -or
            (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running' -or
            (Get-FileHash -Algorithm SHA256 -LiteralPath $installedExe).Hash -ne $oldExeHash) {
            throw 'Update did not preserve the unknown runtime file and previous setup.'
        }
        $blockedRemoval = Start-Process -FilePath $installedExe -ArgumentList '--uninstall' -Wait -PassThru
        if ($blockedRemoval.ExitCode -eq 0 -or -not (Test-Path -LiteralPath $unknownRuntime) -or
            (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running' -or
            ($registrationState -eq 'registered:0' -and -not (Test-Path -LiteralPath $registration))) {
            throw 'Uninstall did not preserve the unknown runtime file and running service.'
        }
    } finally { Remove-Item -LiteralPath $unknownRuntime -Force -ErrorAction Stop }
    $update = Invoke-SetupAndCapture $updateExe '--update' 0 'Signed bootstrapper update'
    if ($update.ExitCode -ne 0 -or (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running' -or
        (Test-Path -LiteralPath "$installedSetup.old") -or
        (Get-FileHash -Algorithm SHA256 -LiteralPath $updateExe).Hash -ne (Get-FileHash -Algorithm SHA256 -LiteralPath $installedExe).Hash) {
        throw 'The signed bootstrapper update did not leave the new installed setup and service healthy.'
    }
    $unknownSetup = Join-Path $installedSetup ('unowned-' + [Guid]::NewGuid().ToString('N') + '.txt')
    if (Test-Path -LiteralPath $unknownSetup) { throw 'Setup preservation fixture already exists.' }
    New-Item -ItemType File -Path $unknownSetup -ErrorAction Stop | Out-Null
    Set-Content -LiteralPath $unknownSetup -Value 'preserve me' -Encoding ascii -ErrorAction Stop
    try {
        $blocked = Start-Process -FilePath $installedExe -ArgumentList '--uninstall' -Wait -PassThru
        if ($blocked.ExitCode -eq 0 -or -not (Test-Path -LiteralPath $unknownSetup) -or
            (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running' -or
            ($registrationState -eq 'registered:0' -and -not (Test-Path -LiteralPath $registration))) {
            throw 'Uninstall did not preserve the unknown setup file and running service.'
        }
    } finally { Remove-Item -LiteralPath $unknownSetup -Force -ErrorAction Stop }
    # A later jpackage install must not overwrite the independently owned
    # standalone runtime, and removing the standalone service must not remove MSI.
    $standaloneHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $installedRoot 'Ozero.exe')).Hash
    $msiAttempted = $true
    $msi = Start-Process -FilePath $JpackageInstaller -ArgumentList @('/quiet', '/norestart') -Wait -PassThru
    $products = @(Get-OzeroMsiProducts)
    if ($msi.ExitCode -ne 0 -or $products.Count -ne 1 -or -not (Test-Path -LiteralPath (Join-Path $msiRoot 'Ozero.exe')) -or
        (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $installedRoot 'Ozero.exe')).Hash -ne $standaloneHash -or
        (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction Stop).Status -ne 'Running') {
        throw 'A later MSI installation changed or collided with the standalone runtime.'
    }
    # Remove both original downloads before exercising the registered uninstaller.
    Remove-Item -LiteralPath $root, $updateRoot, $failureRoot -Recurse -Force -ErrorAction Stop
    if ($registrationState -eq 'registered:0') {
        # Permit release and ACL checks, but fail the file update after the
        # service, runtime and registry transition have already committed.
        $reader = [IO.File]::Open($registrationStatePath, [IO.FileMode]::Open,
            [IO.FileAccess]::Read, [IO.FileShare]::Read)
        try {
            $interrupted = Start-Process -FilePath $installedExe -ArgumentList '--uninstall' -Wait -PassThru
            if ($interrupted.ExitCode -in @(0, 3010) -or
                [IO.File]::ReadAllText($registrationStatePath) -cne 'registered:0' -or
                (Get-ItemProperty -LiteralPath $registration -ErrorAction Stop).OzeroPendingRemoval -ne 1 -or
                (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or
                (Test-Path -LiteralPath $installedRoot)) {
                throw 'Could not reproduce interruption between removal markers.'
            }
        } finally { $reader.Dispose() }
    }
    $remove = Invoke-SetupAndCapture $installedExe '--uninstall' 3010 'Installed signed bootstrapper removal'
    if ($remove.ExitCode -ne 3010) { throw "Installed uninstaller did not request restart: $($remove.ExitCode)." }
    if ((Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue) -or
        (Test-Path -LiteralPath $installedRoot) -or
        ($registrationState -eq 'registered:0' -and (Test-Path -LiteralPath $registration)) -or
        -not (Test-Path -LiteralPath (Join-Path $msiRoot 'Ozero.exe')) -or @(Get-OzeroMsiProducts).Count -ne 1) {
        throw 'Uninstall left the service, application, or Apps & Features registration behind.'
    }
    if ($foreignRegistrationCreated -and (Get-ItemProperty -LiteralPath $registration -ErrorAction Stop).FixtureOwner -ne 'foreign') {
        throw 'Uninstall changed the foreign registration.'
    }
    $pending = (Get-ItemProperty -LiteralPath 'HKLM:\SYSTEM\CurrentControlSet\Control\Session Manager' -Name PendingFileRenameOperations).PendingFileRenameOperations
    foreach ($name in @('Ozero-Service-Setup.exe', 'Invoke-ServiceBootstrap.ps1', 'uninstall-network-service.ps1', 'NetworkServicePackage.psm1', 'registration-state.txt')) {
        if (-not @($pending | Where-Object { $_ -like "*$installedSetup\$name" }).Count) {
            throw "Installed setup file was not scheduled for reboot cleanup: $name"
        }
    }
} catch { $primaryFailure = $_ } finally {
    if ($foreignRegistrationCreated) {
        try {
            $foreign = Get-Item -LiteralPath $registration -ErrorAction Stop
            if (@($foreign.GetSubKeyNames()).Count -or @($foreign.GetValueNames()).Count -ne 1 -or
                $foreign.GetValue('FixtureOwner') -ne 'foreign') { throw 'Foreign registration changed; preserve it.' }
            Remove-Item -LiteralPath $registration -ErrorAction Stop
        } catch { $cleanupFailure = $_ }
    }
    try {
        if ((Test-Path -LiteralPath $installedExe) -and (Get-Service -Name 'OzeroNetworkBroker' -ErrorAction SilentlyContinue)) {
            $process = Invoke-SetupAndCapture $installedExe '--uninstall' 3010 'Bootstrapper cleanup removal'
            if ($process.ExitCode -ne 3010) { throw "Bootstrapper cleanup failed: $($process.ExitCode)." }
        }
        if (Test-Path -LiteralPath $installedRoot) { throw 'Installation remains; preserving it for investigation.' }
    } catch { $cleanupFailure = $_ }
    if ($msiAttempted) {
        try {
            $products = @(Get-OzeroMsiProducts)
            if ($products.Count -gt 1) { throw 'Multiple MSI registrations found; preserve them.' }
            if ($products.Count -eq 1) {
                $system = [Environment]::GetFolderPath([Environment+SpecialFolder]::System)
                $uninstall = Start-Process -FilePath (Join-Path $system 'msiexec.exe') `
                    -ArgumentList @('/x', $products[0].PSChildName, '/qn', '/norestart') -Wait -PassThru
                if ($uninstall.ExitCode -ne 0) { throw "MSI cleanup failed: $($uninstall.ExitCode)." }
            } elseif (Test-Path -LiteralPath $msiRoot) { throw 'MSI runtime has no identifiable product; preserve it.' }
        } catch { if (-not $cleanupFailure) { $cleanupFailure = $_ } }
    }
    # Find the unique test subject as well as the returned thumbprint, so a
    # failure between key creation and assignment cannot leave trust behind.
    $testThumbprints = @($thumbprint)
    try {
        $testThumbprints += @(Get-ChildItem -Path Cert:\LocalMachine\My -ErrorAction Stop |
            Where-Object { $_.Subject -eq $certificateSubject } | ForEach-Object Thumbprint)
    } catch { if (-not $cleanupFailure) { $cleanupFailure = $_ } }
    foreach ($testThumbprint in @($testThumbprints | Where-Object { $_ } | Select-Object -Unique)) {
        # Attempt every store independently even if an earlier removal fails.
        foreach ($store in @('TrustedPublisher', 'Root', 'My')) {
            try {
                $path = "Cert:\LocalMachine\$store\$testThumbprint"
                if (Test-Path -LiteralPath $path) {
                    if ($store -eq 'My') { Remove-Item -LiteralPath $path -DeleteKey -Force -ErrorAction Stop }
                    else { Remove-Item -LiteralPath $path -Force -ErrorAction Stop }
                }
                if (Test-Path -LiteralPath $path) { throw "Test certificate remains in $store." }
            } catch { if (-not $cleanupFailure) { $cleanupFailure = $_ } }
        }
    }
    try {
        if ($certificateFileCreated) { Remove-Item -LiteralPath $certificatePath -Force -ErrorAction SilentlyContinue }
        foreach ($path in @($root, $updateRoot, $failureRoot)) {
            if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop }
        }
    } catch { if (-not $cleanupFailure) { $cleanupFailure = $_ } }
}
if ($cleanupFailure) { Write-Warning "Bootstrapper smoke cleanup failed: $($cleanupFailure.Exception.Message)" }
if ($primaryFailure) { throw $primaryFailure }
if ($cleanupFailure) { throw $cleanupFailure }
