param(
    [Parameter(Mandatory = $true)]
    [string] $ExecutablePath,
    [Parameter(Mandatory = $true)]
    [ValidateSet('--windows-network-service-healthcheck', '--windows-package-smoke')]
    [string] $ArgumentList,
    [Parameter(Mandatory = $true)]
    [ValidateRange(1, 600)]
    [int] $TimeoutSeconds
)

$ErrorActionPreference = 'Stop'

$source = @'
using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;

namespace Ozero.Ci
{
    public sealed class RestrictedTokenProcess : IDisposable
    {
        private const UInt32 TokenAssignPrimary = 0x0001;
        private const UInt32 TokenDuplicate = 0x0002;
        private const UInt32 TokenQuery = 0x0008;
        private const UInt32 TokenAdjustDefault = 0x0080;
        private const UInt32 DISABLE_MAX_PRIVILEGE = 0x0001;
        private const UInt32 LUA_TOKEN = 0x0004;
        private const UInt32 CREATE_SUSPENDED = 0x00000004;
        private const UInt32 CreateUnicodeEnvironment = 0x00000400;
        private const UInt32 WaitObject0 = 0x00000000;
        private const UInt32 WaitTimeout = 0x00000102;
        private const UInt32 SecurityImpersonation = 2;
        private const Int32 ErrorInsufficientBuffer = 122;
        private const Int32 TokenUserClass = 1;
        private const Int32 TokenDefaultDaclClass = 6;
        private const Int32 TokenSessionIdClass = 12;
        private const Int32 TokenElevationClass = 20;
        private const UInt16 StartfUseShowWindow = 0x0001;
        private const UInt16 SwHide = 0;

        private readonly IntPtr processHandle;
        private bool disposed;

        public Int32 Id { get; private set; }

        private RestrictedTokenProcess(IntPtr handle, Int32 id)
        {
            processHandle = handle;
            Id = id;
        }

        public static RestrictedTokenProcess Start(String executablePath, String arguments)
        {
            ValidateExecutable(executablePath, arguments);

            IntPtr parentToken = IntPtr.Zero;
            IntPtr restrictedToken = IntPtr.Zero;
            IntPtr childToken = IntPtr.Zero;
            PROCESS_INFORMATION processInfo = new PROCESS_INFORMATION();
            Boolean processCreated = false;
            try
            {
                if (!OpenProcessToken(GetCurrentProcess(), TokenQuery | TokenDuplicate | TokenAssignPrimary | TokenAdjustDefault, out parentToken))
                {
                    ThrowLastError("Could not open the runner access token");
                }

                String parentSid = ReadUserSid(parentToken);
                Int32 parentSession = ReadSessionId(parentToken);
                RecordStage("package:pipe-runner-token-dacl-" + ReadDefaultDaclCategory(parentToken));
                UInt32 activeSession = WTSGetActiveConsoleSessionId();
                if (activeSession == 0xFFFFFFFF || parentSession < 0 || (UInt32)parentSession != activeSession)
                {
                    throw new InvalidOperationException("The runner token is not in the active console session");
                }

                if (!CreateRestrictedToken(
                    parentToken,
                    DISABLE_MAX_PRIVILEGE | LUA_TOKEN,
                    0,
                    IntPtr.Zero,
                    0,
                    IntPtr.Zero,
                    0,
                    IntPtr.Zero,
                    out restrictedToken))
                {
                    ThrowLastError("Could not create a limited runner token");
                }

                VerifyLimitedToken(restrictedToken, parentSid, parentSession, "restricted runner token");
                // The hosted runner can grant pipe access solely through its now-disabled admin group.
                SetPrivateObjectAcl(restrictedToken, new SecurityIdentifier(parentSid));
                RequirePrivateObjectAcl(restrictedToken, "restricted");

                STARTUPINFO startupInfo = new STARTUPINFO();
                startupInfo.cb = Marshal.SizeOf(typeof(STARTUPINFO));
                startupInfo.lpDesktop = "winsta0\\default";
                startupInfo.dwFlags = StartfUseShowWindow;
                startupInfo.wShowWindow = SwHide;
                StringBuilder commandLine = new StringBuilder("\"" + executablePath + "\" " + arguments);
                if (!CreateProcessAsUserW(
                    restrictedToken,
                    executablePath,
                    commandLine,
                    IntPtr.Zero,
                    IntPtr.Zero,
                    false,
                    CREATE_SUSPENDED | CreateUnicodeEnvironment,
                    IntPtr.Zero,
                    Path.GetDirectoryName(executablePath),
                    ref startupInfo,
                    out processInfo))
                {
                    ThrowLastError("Could not start the installed smoke with the limited token");
                }
                processCreated = true;
                RecordStage("process-created pid=" + processInfo.dwProcessId);

                if (!OpenProcessToken(processInfo.hProcess, TokenQuery | TokenDuplicate, out childToken))
                {
                    ThrowLastError("Could not inspect the installed smoke token");
                }
                VerifyLimitedToken(childToken, parentSid, parentSession, "installed smoke token");
                RecordStage("child-token-verified");
                RequirePrivateObjectAcl(childToken, "early");

                if (ResumeThread(processInfo.hThread) == 0xFFFFFFFF)
                {
                    ThrowLastError("Could not resume the limited-token smoke process");
                }
                RecordStage("process-resumed");

                CloseHandle(processInfo.hThread);
                processInfo.hThread = IntPtr.Zero;
                IntPtr process = processInfo.hProcess;
                processInfo.hProcess = IntPtr.Zero;
                return new RestrictedTokenProcess(process, processInfo.dwProcessId);
            }
            catch
            {
                if (processCreated && processInfo.hProcess != IntPtr.Zero)
                {
                    TerminateProcess(processInfo.hProcess, 1);
                }
                throw;
            }
            finally
            {
                if (childToken != IntPtr.Zero) CloseHandle(childToken);
                if (restrictedToken != IntPtr.Zero) CloseHandle(restrictedToken);
                if (parentToken != IntPtr.Zero) CloseHandle(parentToken);
                if (processInfo.hThread != IntPtr.Zero) CloseHandle(processInfo.hThread);
                if (processInfo.hProcess != IntPtr.Zero) CloseHandle(processInfo.hProcess);
            }
        }

        public Boolean WaitForExit(Int32 milliseconds)
        {
            EnsureNotDisposed();
            UInt32 result = WaitForSingleObject(processHandle, checked((UInt32)milliseconds));
            if (result == WaitObject0)
            {
                RecordStage("process-exited");
                return true;
            }
            if (result == WaitTimeout)
            {
                RecordStage("process-wait-timeout");
                return false;
            }
            ThrowLastError("Could not wait for the installed smoke process");
            return false;
        }

        public static void RecordStage(String stage)
        {
            String path = Environment.GetEnvironmentVariable("OZERO_WINDOWS_HEALTHCHECK_STAGE");
            if (String.IsNullOrEmpty(path)) return;
            try
            {
                File.AppendAllText(path, stage + Environment.NewLine, Encoding.UTF8);
            }
            catch
            {
                // Diagnostic stage reporting must not change the limited-token launch.
            }
        }

        public Int32 ExitCode
        {
            get
            {
                EnsureNotDisposed();
                UInt32 code;
                if (!GetExitCodeProcess(processHandle, out code))
                {
                    ThrowLastError("Could not read the installed smoke exit code");
                }
                return unchecked((Int32)code);
            }
        }

        public void Dispose()
        {
            if (disposed) return;
            disposed = true;
            CloseHandle(processHandle);
        }

        private void EnsureNotDisposed()
        {
            if (disposed) throw new ObjectDisposedException("RestrictedTokenProcess");
        }

        private static void ValidateExecutable(String executablePath, String arguments)
        {
            String expected = Path.GetFullPath(Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
                "Ozero",
                "Ozero.exe"));
            String actual = Path.GetFullPath(executablePath);
            if (!String.Equals(actual, expected, StringComparison.OrdinalIgnoreCase) || !File.Exists(actual))
            {
                throw new InvalidOperationException("The limited-token launch path is not the installed Ozero executable");
            }
            if (arguments != "--windows-package-smoke" && arguments != "--windows-network-service-healthcheck")
            {
                throw new InvalidOperationException("The limited-token launch argument is not allowlisted");
            }
        }

        private static void VerifyLimitedToken(IntPtr token, String expectedSid, Int32 expectedSession, String label)
        {
            TOKEN_ELEVATION elevation;
            UInt32 returned;
            if (!GetTokenInformation(token, TokenElevationClass, out elevation, (UInt32)Marshal.SizeOf(typeof(TOKEN_ELEVATION)), out returned))
            {
                ThrowLastError("Could not verify elevation for the " + label);
            }
            if (elevation.TokenIsElevated != 0)
            {
                throw new InvalidOperationException("The " + label + " is elevated");
            }
            if (!String.Equals(ReadUserSid(token), expectedSid, StringComparison.OrdinalIgnoreCase))
            {
                throw new InvalidOperationException("The " + label + " changed the runner user SID");
            }
            if (ReadSessionId(token) != expectedSession || (UInt32)expectedSession != WTSGetActiveConsoleSessionId())
            {
                throw new InvalidOperationException("The " + label + " is outside the runner console session");
            }
            if (IsAdministrator(token))
            {
                throw new InvalidOperationException("The " + label + " retains the Administrators group");
            }
            using (WindowsIdentity identity = new WindowsIdentity(token))
            {
                SecurityIdentifier authenticatedUsers = new SecurityIdentifier("S-1-5-11");
                if (identity.Groups == null || !identity.Groups.Contains(authenticatedUsers))
                {
                    throw new InvalidOperationException("The " + label + " is missing the Authenticated Users group");
                }
            }
        }

        private static String ReadUserSid(IntPtr token)
        {
            UInt32 required;
            GetTokenInformation(token, TokenUserClass, IntPtr.Zero, 0, out required);
            Int32 error = Marshal.GetLastWin32Error();
            if (error != ErrorInsufficientBuffer || required == 0)
            {
                throw new InvalidOperationException("Could not size the access token user SID");
            }
            IntPtr buffer = Marshal.AllocHGlobal(checked((Int32)required));
            try
            {
                if (!GetTokenInformation(token, TokenUserClass, buffer, required, out required))
                {
                    ThrowLastError("Could not read the access token user SID");
                }
                SID_AND_ATTRIBUTES user = (SID_AND_ATTRIBUTES)Marshal.PtrToStructure(buffer, typeof(SID_AND_ATTRIBUTES));
                IntPtr stringSid;
                if (!ConvertSidToStringSidW(user.Sid, out stringSid))
                {
                    ThrowLastError("Could not format the access token user SID");
                }
                try
                {
                    return Marshal.PtrToStringUni(stringSid);
                }
                finally
                {
                    LocalFree(stringSid);
                }
            }
            finally
            {
                Marshal.FreeHGlobal(buffer);
            }
        }

        public static RawAcl PrivateObjectAcl(SecurityIdentifier user)
        {
            RawAcl acl = new RawAcl(GenericAcl.AclRevision, 1);
            acl.InsertAce(0, new CommonAce(AceFlags.None, AceQualifier.AccessAllowed, 0x10000000, user, false, null));
            return acl;
        }

        private static void SetPrivateObjectAcl(IntPtr token, SecurityIdentifier user)
        {
            RawAcl acl = PrivateObjectAcl(user);
            Byte[] data = new Byte[acl.BinaryLength];
            acl.GetBinaryForm(data, 0);
            IntPtr buffer = Marshal.AllocHGlobal(IntPtr.Size + data.Length);
            try
            {
                IntPtr pointer = IntPtr.Add(buffer, IntPtr.Size);
                Marshal.Copy(data, 0, pointer, data.Length);
                Marshal.WriteIntPtr(buffer, pointer);
                if (!SetTokenInformation(token, TokenDefaultDaclClass, buffer, (UInt32)IntPtr.Size))
                    ThrowLastError("Could not set private limited-token object permissions");
            }
            finally { Marshal.FreeHGlobal(buffer); }
        }

        private static void RequirePrivateObjectAcl(IntPtr token, String stage)
        {
            String category = ReadDefaultDaclCategory(token, true);
            RecordStage("package:pipe-" + stage + "-token-dacl-" + category);
            if (category != "user-allow-present")
                throw new InvalidOperationException("Limited-token object permissions were not retained");
        }

        private static String ReadDefaultDaclCategory(IntPtr token, Boolean requirePrivate = false)
        {
            IntPtr buffer = IntPtr.Zero;
            try
            {
                UInt32 required;
                GetTokenInformation(token, TokenDefaultDaclClass, IntPtr.Zero, 0, out required);
                if (Marshal.GetLastWin32Error() != ErrorInsufficientBuffer || required < (UInt32)IntPtr.Size)
                    return "unavailable";
                buffer = Marshal.AllocHGlobal(checked((Int32)required));
                if (!GetTokenInformation(token, TokenDefaultDaclClass, buffer, required, out required))
                    return "unavailable";
                IntPtr acl = Marshal.ReadIntPtr(buffer);
                if (acl == IntPtr.Zero) return "null";
                Int32 length = unchecked((UInt16)Marshal.ReadInt16(acl, 2));
                if (length < 8) return "unavailable";
                Byte[] data = new Byte[length];
                Marshal.Copy(acl, data, 0, length);
                RawAcl actual = new RawAcl(data, 0);
                SecurityIdentifier user = new SecurityIdentifier(ReadUserSid(token));
                if (requirePrivate && (actual.Count != 1 || !actual[0].Equals(PrivateObjectAcl(user)[0])))
                    return "unavailable";
                return DescribeDefaultDacl(actual, user);
            }
            catch { return "unavailable"; }
            finally { if (buffer != IntPtr.Zero) Marshal.FreeHGlobal(buffer); }
        }

        public static String DescribeDefaultDacl(RawAcl acl, SecurityIdentifier user)
        {
            if (acl == null) return "null";
            foreach (GenericAce ace in acl)
            {
                QualifiedAce qualified = ace as QualifiedAce;
                if (qualified != null && qualified.AceQualifier == AceQualifier.AccessAllowed &&
                    qualified.SecurityIdentifier.Equals(user)) return "user-allow-present";
            }
            return "user-allow-absent";
        }

        private static Int32 ReadSessionId(IntPtr token)
        {
            Int32 session;
            UInt32 returned;
            if (!GetTokenInformation(token, TokenSessionIdClass, out session, sizeof(Int32), out returned))
            {
                ThrowLastError("Could not read the access token session ID");
            }
            return session;
        }

        private static Boolean IsAdministrator(IntPtr token)
        {
            IntPtr adminSid;
            IntPtr impersonationToken = IntPtr.Zero;
            if (!ConvertStringSidToSidW("S-1-5-32-544", out adminSid))
            {
                ThrowLastError("Could not create the Administrators SID");
            }
            try
            {
                if (!DuplicateToken(token, SecurityImpersonation, out impersonationToken))
                {
                    ThrowLastError("Could not create an impersonation token for Administrators membership inspection");
                }
                Boolean member;
                if (!CheckTokenMembership(impersonationToken, adminSid, out member))
                {
                    ThrowLastError("Could not inspect Administrators membership");
                }
                return member;
            }
            finally
            {
                if (impersonationToken != IntPtr.Zero) CloseHandle(impersonationToken);
                LocalFree(adminSid);
            }
        }

        private static void ThrowLastError(String message)
        {
            throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error(), message);
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct STARTUPINFO
        {
            public Int32 cb;
            public String lpReserved;
            public String lpDesktop;
            public String lpTitle;
            public Int32 dwX;
            public Int32 dwY;
            public Int32 dwXSize;
            public Int32 dwYSize;
            public Int32 dwXCountChars;
            public Int32 dwYCountChars;
            public Int32 dwFillAttribute;
            public UInt32 dwFlags;
            public UInt16 wShowWindow;
            public UInt16 cbReserved2;
            public IntPtr lpReserved2;
            public IntPtr hStdInput;
            public IntPtr hStdOutput;
            public IntPtr hStdError;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct PROCESS_INFORMATION
        {
            public IntPtr hProcess;
            public IntPtr hThread;
            public Int32 dwProcessId;
            public Int32 dwThreadId;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct TOKEN_ELEVATION
        {
            public Int32 TokenIsElevated;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct SID_AND_ATTRIBUTES
        {
            public IntPtr Sid;
            public UInt32 Attributes;
        }

        [DllImport("kernel32.dll")]
        private static extern IntPtr GetCurrentProcess();

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern Boolean CloseHandle(IntPtr handle);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern UInt32 WaitForSingleObject(IntPtr handle, UInt32 milliseconds);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern Boolean GetExitCodeProcess(IntPtr process, out UInt32 exitCode);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern UInt32 ResumeThread(IntPtr thread);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern Boolean TerminateProcess(IntPtr process, UInt32 exitCode);

        [DllImport("kernel32.dll")]
        private static extern UInt32 WTSGetActiveConsoleSessionId();

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr LocalFree(IntPtr memory);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern Boolean OpenProcessToken(IntPtr process, UInt32 desiredAccess, out IntPtr token);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern Boolean CreateRestrictedToken(
            IntPtr existingToken,
            UInt32 flags,
            UInt32 disableSidCount,
            IntPtr sidsToDisable,
            UInt32 deletePrivilegeCount,
            IntPtr privilegesToDelete,
            UInt32 restrictedSidCount,
            IntPtr sidsToRestrict,
            out IntPtr newToken);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern Boolean SetTokenInformation(
            IntPtr token, Int32 informationClass, IntPtr information, UInt32 informationLength);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern Boolean GetTokenInformation(
            IntPtr token,
            Int32 informationClass,
            out TOKEN_ELEVATION information,
            UInt32 informationLength,
            out UInt32 returnLength);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern Boolean GetTokenInformation(
            IntPtr token,
            Int32 informationClass,
            out Int32 information,
            UInt32 informationLength,
            out UInt32 returnLength);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern Boolean GetTokenInformation(
            IntPtr token,
            Int32 informationClass,
            IntPtr information,
            UInt32 informationLength,
            out UInt32 returnLength);

        [DllImport("advapi32.dll", EntryPoint = "CreateProcessAsUserW", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern Boolean CreateProcessAsUserW(
            IntPtr token,
            String applicationName,
            StringBuilder commandLine,
            IntPtr processAttributes,
            IntPtr threadAttributes,
            Boolean inheritHandles,
            UInt32 creationFlags,
            IntPtr environment,
            String currentDirectory,
            ref STARTUPINFO startupInfo,
            out PROCESS_INFORMATION processInformation);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern Boolean CheckTokenMembership(IntPtr token, IntPtr sidToCheck, out Boolean isMember);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern Boolean DuplicateToken(IntPtr existingToken, UInt32 impersonationLevel, out IntPtr duplicateToken);

        [DllImport("advapi32.dll", EntryPoint = "ConvertSidToStringSidW", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern Boolean ConvertSidToStringSidW(IntPtr sid, out IntPtr stringSid);

        [DllImport("advapi32.dll", EntryPoint = "ConvertStringSidToSidW", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern Boolean ConvertStringSidToSidW(String stringSid, out IntPtr sid);
    }
}
'@

if ($null -eq ('Ozero.Ci.RestrictedTokenProcess' -as [type])) {
    Add-Type -TypeDefinition $source -Language CSharp
}
. (Join-Path $PSScriptRoot 'Get-SafeSmokeStages.ps1')

$localAppData = $env:LOCALAPPDATA
if ([string]::IsNullOrWhiteSpace($localAppData)) {
    throw 'The limited-token smoke requires the interactive user profile.'
}
$userTempDirectory = Join-Path $localAppData 'Temp'
[System.IO.Directory]::CreateDirectory($userTempDirectory) | Out-Null
$previousTemp = $env:TEMP
$previousTmp = $env:TMP
$previousTmpdir = $env:TMPDIR
$env:TEMP = $userTempDirectory
$env:TMP = $userTempDirectory
$env:TMPDIR = $userTempDirectory
try {
    $process = [Ozero.Ci.RestrictedTokenProcess]::Start($ExecutablePath, $ArgumentList)
} finally {
    if ($null -eq $previousTemp) {
        Remove-Item Env:TEMP -ErrorAction SilentlyContinue
    } else {
        $env:TEMP = $previousTemp
    }
    if ($null -eq $previousTmp) {
        Remove-Item Env:TMP -ErrorAction SilentlyContinue
    } else {
        $env:TMP = $previousTmp
    }
    if ($null -eq $previousTmpdir) {
        Remove-Item Env:TMPDIR -ErrorAction SilentlyContinue
    } else {
        $env:TMPDIR = $previousTmpdir
    }
}
try {
    if (-not $process.WaitForExit($TimeoutSeconds * 1000)) {
        & (Join-Path $env:SystemRoot 'System32/taskkill.exe') /PID $process.Id /T /F | Out-Null
        if (-not $process.WaitForExit(15000)) {
            throw 'The limited-token Ozero smoke process tree did not terminate after taskkill.'
        }
        [Ozero.Ci.RestrictedTokenProcess]::RecordStage('deadline-expired')
        $stagePath = $env:OZERO_WINDOWS_HEALTHCHECK_STAGE
        $stages = 'stage summary unavailable'
        if ($stagePath) {
            try { $stages = Get-SafeSmokeStages -Path $stagePath } catch { }
        }
        $timeoutMessage = "The limited-token Ozero smoke ($ArgumentList) exceeded its " +
            "$TimeoutSeconds-second deadline. Stages: $stages"
        throw $timeoutMessage
    }
    if ($process.ExitCode -ne 0) {
        $stagePath = $env:OZERO_WINDOWS_HEALTHCHECK_STAGE
        $stages = 'stage summary unavailable'
        if ($stagePath) {
            try { $stages = Get-SafeSmokeStages -Path $stagePath } catch { }
        }
        throw "The limited-token Ozero smoke exited with code $($process.ExitCode). Stages: $stages"
    }
    if ($ArgumentList -eq '--windows-package-smoke') {
        Assert-PacketSmokeStages -Path $env:OZERO_WINDOWS_HEALTHCHECK_STAGE
    }
}
finally {
    $process.Dispose()
}
