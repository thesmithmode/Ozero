using namespace System.Management.Automation.Language

function Convert-TestSource($path) {
    $source = [IO.File]::ReadAllText($path)
    $errors = $null
    $tree = [Parser]::ParseInput($source, [ref]$null, [ref]$errors)
    if ($errors) { throw $errors[0] }
    $name = Split-Path $path -Leaf
    $lines = @{}
    $branches = @{}
    $global:ozCoverage[$name] = @{ lines = $lines; branches = $branches }
    $edits = [Collections.Generic.List[object]]::new()
    function Edit($offset, $length, $replacement) {
        $edits.Add(@{ Offset = $offset; Length = $length; Value = $replacement })
    }
    function Probe($node, $kind, $outcome) {
        $key = "$($node.Extent.StartLineNumber):$($node.Extent.StartColumnNumber):${kind}:$outcome"
        $branches[$key] = 0
        return "`$global:ozCoverage['$name'].branches['$key']++"
    }

    foreach ($node in $tree.FindAll({ $true }, $true)) {
        $span = $node.Extent
        if ($node -is [CommandAst]) {
            $cmd = $node.GetCommandName()
            if ($cmd -eq "Import-Module" -and $span.Text -ne "Import-Module (Join-Path `$PSScriptRoot 'NetworkServicePackage.psm1') -Force") {
                throw "Unexpected module import in $name"
            }
            switch ($cmd) {
                { $_ -in @('Get-Service','Start-Service','Stop-Service','Get-CimInstance','Start-Process',
                    'Get-AuthenticodeSignature','sc.exe','New-Service','icacls.exe','Start-Sleep','New-Item','Copy-Item',
                    'Move-Item','Remove-Item','Get-ChildItem','Get-Content','Get-FileHash','Get-Item',
                    'Set-Content','Test-Path','Resolve-Path','Get-ItemProperty','Get-Acl') } {
                    $token = $node.CommandElements[0].Extent
                    Edit $token.StartOffset $token.Text.Length "Mock-$cmd"
                }
                { $_ -in @('Join-Path','Split-Path','ConvertTo-Json','Out-Null','Write-Host','Import-Module',
                    'Export-ModuleMember','Assert-Administrator','Assert-PinnedSignature','Test-OzeroPackage','Get-OzeroMsiProductCode',
                    'Set-OzeroInstallAcl','Set-OzeroServiceDataAcl','New-OzeroProtectedDirectory','Assert-OzeroSafeTree','Assert-OzeroSafeAncestors','Assert-OzeroSafeItem','Assert-OzeroProtectedParent','Wait-OzeroServiceTransition',
                    'Get-OzeroServiceRuntimeSnapshot','Stop-OzeroService') } {}
                default { throw "Unreviewed command $cmd in $name" }
            }
        }
        if ($node -is [InvokeMemberExpressionAst]) {
            switch ($span.Text) {
                '[Security.Principal.WindowsIdentity]::GetCurrent()' { Edit $span.StartOffset $span.Text.Length '$global:ozFake.identity' }
                '[Security.Principal.WindowsPrincipal]::new($identity)' { Edit $span.StartOffset $span.Text.Length '$global:ozFake.principal' }
                '[DateTime]::UtcNow.AddSeconds(15)' { Edit $span.StartOffset $span.Text.Length '$global:ozFake.deadline' }
                '[Security.AccessControl.DirectorySecurity]::new()' { Edit $span.StartOffset $span.Text.Length '[pscustomobject]@{}' }
                '$security.SetSecurityDescriptorSddlForm(''O:BAG:BAD:P(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)'')' { Edit $span.StartOffset $span.Text.Length '$null' }
                '[IO.FileSystemAclExtensions]::Create($directory, $security)' { Edit $span.StartOffset $span.Text.Length '$(Mock-CreateProtectedDirectory $Path)' }
            }
        }
        if ($node -is [MemberExpressionAst] -and $span.Text -eq '[Environment]::Is64BitProcess') {
            Edit $span.StartOffset $span.Text.Length '$global:ozFake.is64BitProcess'
        }
        if ($node -is [VariableExpressionAst] -and $span.Text -like '$env:*') {
            Edit $span.StartOffset $span.Text.Length ('$global:ozFake.' + $span.Text.Substring(5))
        }
        if (($node.Parent -is [NamedBlockAst] -or $node.Parent -is [StatementBlockAst]) -and
            $node.Parent.Statements -contains $node -and $node -isnot [FunctionDefinitionAst]) {
            $line = [string]$span.StartLineNumber
            $lines[$line] = 0
            Edit $span.StartOffset 0 "`$global:ozCoverage['$name'].lines['$line']++; "
        }
        if ($node -is [IfStatementAst] -or $node -is [WhileStatementAst]) {
            $conditions = if ($node -is [IfStatementAst]) { $node.Clauses.Item1 } else { $node.Condition }
            foreach ($condition in $conditions) {
                $yes = Probe $condition condition true
                $no = Probe $condition condition false
                Edit $condition.Extent.StartOffset 0 '$(if ('
                Edit $condition.Extent.EndOffset 0 ") { $yes; `$true } else { $no; `$false })"
            }
        }
        if ($node -is [ForEachStatementAst]) {
            Edit ($node.Body.Extent.StartOffset + 1) 0 " $(Probe $node foreach item); "
            Edit $span.EndOffset 0 "; $(Probe $node foreach complete)"
        }
    }
    foreach ($edit in ($edits | Sort-Object Offset, Length -Descending)) {
        $source = $source.Remove($edit.Offset, $edit.Length).Insert($edit.Offset, $edit.Value)
    }
    [void][scriptblock]::Create($source)
    return $source
}
