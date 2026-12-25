#define UNICODE
#define _UNICODE
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <sddl.h>
#include <aclapi.h>
#include <shlobj.h>
#include <wincrypt.h>
#include <wintrust.h>
#include <softpub.h>
#include <bcrypt.h>
#include <string>
#include <vector>
#include <stdexcept>
#include <cwchar>
#include <OzeroReleasePins.h>

namespace {
struct Failure : std::runtime_error { explicit Failure(const char* message) : std::runtime_error(message) {} };
void require(bool value, const char* message) { if (!value) throw Failure(message); }
// Only Kernel32 is imported: setup may be located in an untrusted directory.
HMODULE systemLibrary(const wchar_t* name) {
    HMODULE library = LoadLibraryExW(name, nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
    require(library != nullptr, "Cannot load a required Windows system library");
    return library;
}
template <typename T> T procedure(HMODULE library, const char* name) {
    FARPROC result = GetProcAddress(library, name);
    require(result != nullptr, "A required Windows system function is unavailable");
    return reinterpret_cast<T>(result);
}
struct Handle {
    HANDLE handle;
    explicit Handle(HANDLE value = INVALID_HANDLE_VALUE) : handle(value) {}
    ~Handle() { if (handle && handle != INVALID_HANDLE_VALUE) CloseHandle(handle); }
    Handle(const Handle&) = delete;
    Handle& operator=(const Handle&) = delete;
};
std::wstring knownFolder(int id) {
    using Function = HRESULT (WINAPI*)(HWND, int, HANDLE, DWORD, LPWSTR);
    wchar_t path[MAX_PATH] = {};
    auto get = procedure<Function>(systemLibrary(L"shell32.dll"), "SHGetFolderPathW");
    require(SUCCEEDED(get(nullptr, id, nullptr, SHGFP_TYPE_CURRENT, path)), "Windows system directory is unavailable");
    return path;
}
std::wstring systemDirectory() {
    wchar_t path[MAX_PATH] = {};
    UINT length = GetSystemDirectoryW(path, MAX_PATH);
    require(length && length < MAX_PATH, "System32 is unavailable");
    return path;
}
std::wstring windowsDirectory() {
    wchar_t path[MAX_PATH] = {};
    UINT length = GetWindowsDirectoryW(path, MAX_PATH);
    require(length && length < MAX_PATH, "Windows directory is unavailable");
    return path;
}
std::wstring parentOf(const std::wstring& path) {
    size_t position = path.find_last_of(L"\\/");
    require(position != std::wstring::npos, "Invalid Windows path");
    return position == 2 && path[1] == L':' ? path.substr(0, 3) : path.substr(0, position);
}
std::wstring hexadecimal(const BYTE* bytes, size_t count) {
    const wchar_t* digits = L"0123456789ABCDEF";
    std::wstring value; value.reserve(count * 2);
    for (size_t i = 0; i < count; ++i) { value.push_back(digits[bytes[i] >> 4]); value.push_back(digits[bytes[i] & 15]); }
    return value;
}
std::wstring selfPath() {
    std::vector<wchar_t> buffer(32768);
    DWORD length = GetModuleFileNameW(nullptr, buffer.data(), static_cast<DWORD>(buffer.size()));
    require(length && length < buffer.size() - 1, "Cannot identify the bootstrapper executable");
    return std::wstring(buffer.data(), length);
}
void verifySelf(const std::wstring& path) {
    HMODULE trust = systemLibrary(L"wintrust.dll"), crypto = systemLibrary(L"crypt32.dll");
    auto verify = procedure<decltype(&WinVerifyTrust)>(trust, "WinVerifyTrust");
    auto provider = procedure<decltype(&WTHelperProvDataFromStateData)>(trust, "WTHelperProvDataFromStateData");
    auto signer = procedure<decltype(&WTHelperGetProvSignerFromChain)>(trust, "WTHelperGetProvSignerFromChain");
    auto property = procedure<decltype(&CertGetCertificateContextProperty)>(crypto, "CertGetCertificateContextProperty");
    WINTRUST_FILE_INFO file = {}; file.cbStruct = sizeof(file); file.pcwszFilePath = path.c_str();
    WINTRUST_DATA data = {}; data.cbStruct = sizeof(data); data.dwUIChoice = WTD_UI_NONE;
    data.fdwRevocationChecks = WTD_REVOKE_WHOLECHAIN; data.dwUnionChoice = WTD_CHOICE_FILE;
    data.pFile = &file; data.dwStateAction = WTD_STATEACTION_VERIFY;
    GUID action = {0x00AAC56B,0xCD44,0x11d0,{0x8C,0xC2,0x00,0xC0,0x4F,0xC2,0x95,0xEE}};
    LONG result = verify(reinterpret_cast<HWND>(INVALID_HANDLE_VALUE), &action, &data);
    bool pinned = false;
    if (result == ERROR_SUCCESS) {
        auto state = provider(data.hWVTStateData);
        auto chain = state ? signer(state, 0, FALSE, 0) : nullptr;
        if (chain && chain->csCertChain && chain->pasCertChain[0].pCert) {
            BYTE digest[20] = {}; DWORD length = sizeof(digest);
            pinned = property(chain->pasCertChain[0].pCert, CERT_SHA1_HASH_PROP_ID, digest, &length) &&
                length == sizeof(digest) && hexadecimal(digest, length) == OZERO_PUBLISHER;
        }
    }
    data.dwStateAction = WTD_STATEACTION_CLOSE;
    verify(reinterpret_cast<HWND>(INVALID_HANDLE_VALUE), &action, &data);
    require(result == ERROR_SUCCESS && pinned, "Bootstrapper signature or publisher is not trusted");
}
struct SecurityApi {
    HMODULE library = systemLibrary(L"advapi32.dll");
    decltype(&ConvertStringSidToSidW) sid = procedure<decltype(&ConvertStringSidToSidW)>(library, "ConvertStringSidToSidW");
    decltype(&ConvertStringSecurityDescriptorToSecurityDescriptorW) descriptor =
        procedure<decltype(&ConvertStringSecurityDescriptorToSecurityDescriptorW)>(library, "ConvertStringSecurityDescriptorToSecurityDescriptorW");
    decltype(&GetNamedSecurityInfoW) security = procedure<decltype(&GetNamedSecurityInfoW)>(library, "GetNamedSecurityInfoW");
    decltype(&GetAclInformation) information = procedure<decltype(&GetAclInformation)>(library, "GetAclInformation");
    decltype(&GetAce) ace = procedure<decltype(&GetAce)>(library, "GetAce");
    decltype(&EqualSid) equal = procedure<decltype(&EqualSid)>(library, "EqualSid");
    PSID system = nullptr, admins = nullptr, installer = nullptr;
    SecurityApi() {
        require(sid(L"S-1-5-18", &system) && sid(L"S-1-5-32-544", &admins) &&
            sid(L"S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464", &installer), "Cannot create trusted SIDs");
    }
    ~SecurityApi() { LocalFree(system); LocalFree(admins); LocalFree(installer); }
    bool trusted(PSID value) const { return value && (equal(value, system) || equal(value, admins) || equal(value, installer)); }
    void check(const std::wstring& path, DWORD mask) {
        DWORD attributes = GetFileAttributesW(path.c_str());
        require(attributes != INVALID_FILE_ATTRIBUTES && (attributes & FILE_ATTRIBUTE_DIRECTORY) &&
            !(attributes & FILE_ATTRIBUTE_REPARSE_POINT), "A workspace ancestor is missing or is a reparse point");
        PSID owner = nullptr; PACL dacl = nullptr; PSECURITY_DESCRIPTOR securityDescriptor = nullptr;
        DWORD result = security(const_cast<LPWSTR>(path.c_str()), SE_FILE_OBJECT,
            OWNER_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION, &owner, nullptr, &dacl, nullptr, &securityDescriptor);
        if (result != ERROR_SUCCESS || !securityDescriptor) throw Failure("Cannot inspect workspace ACL");
        try {
            require(trusted(owner) && dacl, "Workspace owner or ACL is not trusted");
            ACL_SIZE_INFORMATION info = {};
            require(information(dacl, &info, sizeof(info), AclSizeInformation) != FALSE, "Cannot inspect workspace ACL");
            for (DWORD i = 0; i < info.AceCount; ++i) {
                void* raw = nullptr; require(ace(dacl, i, &raw) != FALSE, "Cannot inspect an ACE");
                auto header = static_cast<ACE_HEADER*>(raw);
                if (header->AceFlags & INHERIT_ONLY_ACE) continue;
                if (header->AceType == ACCESS_ALLOWED_ACE_TYPE) {
                    auto entry = static_cast<ACCESS_ALLOWED_ACE*>(raw);
                    if ((entry->Mask & mask) && !trusted(&entry->SidStart)) throw Failure("Workspace ancestor grants unsafe access");
                } else if (header->AceType != ACCESS_DENIED_ACE_TYPE && header->AceType != SYSTEM_AUDIT_ACE_TYPE) {
                    throw Failure("Unsupported workspace ACE type");
                }
            }
        } catch (...) { LocalFree(securityDescriptor); throw; }
        LocalFree(securityDescriptor);
    }
};
std::wstring makeWorkspace(const std::wstring& parent) {
    SecurityApi acl;
    for (std::wstring path = parent;;) {
        acl.check(path, 0x100D0040u);
        std::wstring next = parentOf(path);
        if (next == path) break;
        path = next;
    }
    auto random = procedure<decltype(&BCryptGenRandom)>(systemLibrary(L"bcrypt.dll"), "BCryptGenRandom");
    BYTE bytes[16] = {};
    require(random(nullptr, bytes, sizeof(bytes), BCRYPT_USE_SYSTEM_PREFERRED_RNG) == 0, "Cannot create workspace identifier");
    std::wstring root = parent + L"\\Ozero-bootstrap-" + hexadecimal(bytes, sizeof(bytes));
    PSECURITY_DESCRIPTOR descriptor = nullptr;
    require(acl.descriptor(L"O:BAG:BAD:P(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)", SDDL_REVISION_1, &descriptor, nullptr),
        "Cannot construct workspace security descriptor");
    SECURITY_ATTRIBUTES attributes = {sizeof(attributes), descriptor, FALSE};
    BOOL created = CreateDirectoryW(root.c_str(), &attributes); LocalFree(descriptor);
    require(created != FALSE, "Cannot create protected workspace");
    try { acl.check(root, 0x500D0156u); } catch (...) { RemoveDirectoryW(root.c_str()); throw; }
    return root;
}
void copyScript(const std::wstring& from, const std::wstring& to) {
    Handle input(CreateFileW(from.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr));
    require(input.handle != INVALID_HANDLE_VALUE, "Cannot open bootstrap script");
    BY_HANDLE_FILE_INFORMATION info = {};
    require(GetFileInformationByHandle(input.handle, &info) && !(info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY)) &&
        info.nFileSizeHigh == 0 && info.nFileSizeLow <= 1024 * 1024, "Invalid bootstrap script");
    Handle output(CreateFileW(to.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr));
    require(output.handle != INVALID_HANDLE_VALUE, "Cannot create protected bootstrap script");
    BYTE buffer[65536]; DWORD count = 0; BOOL success = TRUE;
    while ((success = ReadFile(input.handle, buffer, sizeof(buffer), &count, nullptr)) && count) {
        DWORD written = 0;
        require(WriteFile(output.handle, buffer, count, &written, nullptr) && written == count, "Cannot copy bootstrap script");
    }
    require(success && FlushFileBuffers(output.handle), "Cannot finish bootstrap script copy");
}
std::wstring hashFile(const std::wstring& path) {
    HMODULE library = systemLibrary(L"bcrypt.dll");
    auto open = procedure<decltype(&BCryptOpenAlgorithmProvider)>(library, "BCryptOpenAlgorithmProvider");
    auto create = procedure<decltype(&BCryptCreateHash)>(library, "BCryptCreateHash");
    auto update = procedure<decltype(&BCryptHashData)>(library, "BCryptHashData");
    auto finish = procedure<decltype(&BCryptFinishHash)>(library, "BCryptFinishHash");
    auto destroy = procedure<decltype(&BCryptDestroyHash)>(library, "BCryptDestroyHash");
    auto close = procedure<decltype(&BCryptCloseAlgorithmProvider)>(library, "BCryptCloseAlgorithmProvider");
    BCRYPT_ALG_HANDLE algorithm = nullptr; BCRYPT_HASH_HANDLE hash = nullptr;
    require(open(&algorithm, BCRYPT_SHA256_ALGORITHM, nullptr, 0) == 0, "Cannot initialize SHA-256");
    std::wstring result;
    try {
        require(create(algorithm, &hash, nullptr, 0, nullptr, 0, 0) == 0, "Cannot create SHA-256 context");
        Handle file(CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr));
        require(file.handle != INVALID_HANDLE_VALUE, "Cannot read protected bootstrap script");
        BYTE buffer[65536]; DWORD count = 0; BOOL success = TRUE;
        while ((success = ReadFile(file.handle, buffer, sizeof(buffer), &count, nullptr)) && count)
            require(update(hash, buffer, count, 0) == 0, "Cannot hash bootstrap script");
        require(success != FALSE, "Cannot read bootstrap script");
        BYTE digest[32] = {}; require(finish(hash, digest, sizeof(digest), 0) == 0, "Cannot finish bootstrap hash");
        result = hexadecimal(digest, sizeof(digest));
        destroy(hash); hash = nullptr;
    } catch (...) { if (hash) destroy(hash); close(algorithm, 0); throw; }
    close(algorithm, 0);
    return result;
}
std::wstring quote(const std::wstring& value) {
    require(value.find_first_of(L"\"\r\n") == std::wstring::npos, "Invalid command argument");
    size_t last = value.find_last_not_of(L'\\');
    size_t trailing = last == std::wstring::npos ? value.size() : value.size() - last - 1;
    return L"\"" + value + std::wstring(trailing, L'\\') + L"\"";
}
void environmentItem(std::wstring& block, const std::wstring& name, const std::wstring& value) {
    block += name + L"=" + value; block.push_back(L'\0');
}
std::wstring readBootstrapStage(const std::wstring& root, const wchar_t* name = L"bootstrap-stage.txt") {
    const auto path = root + L"\\" + name;
    Handle file(CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr));
    if (file.handle == INVALID_HANDLE_VALUE) return L"not-recorded";
    BY_HANDLE_FILE_INFORMATION info = {};
    if (!GetFileInformationByHandle(file.handle, &info) ||
        (info.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) ||
        info.nFileSizeHigh != 0 || info.nFileSizeLow == 0 || info.nFileSizeLow > 64) return L"invalid-record";
    char value[65] = {}; DWORD count = 0;
    if (!ReadFile(file.handle, value, info.nFileSizeLow, &count, nullptr) || count != info.nFileSizeLow) return L"unreadable";
    std::wstring result;
    for (DWORD i = 0; i < count; ++i) {
        const char c = value[i];
        if (!((c >= 'a' && c <= 'z') || c == '-')) return L"invalid-record";
        result.push_back(static_cast<wchar_t>(c));
    }
    return result;
}
DWORD launch(const std::wstring& action, const std::wstring& source, const std::wstring& root,
    const std::wstring& executable, const std::wstring& bootstrapperHash) {
    const auto system = systemDirectory(), windows = windowsDirectory();
    const auto programData = knownFolder(CSIDL_COMMON_APPDATA), programFiles = knownFolder(CSIDL_PROGRAM_FILES);
    const std::wstring powershell = system + L"\\WindowsPowerShell\\v1.0\\powershell.exe";
    const std::wstring script = root + L"\\Invoke-ServiceBootstrap.ps1";
    std::wstring command = quote(powershell) + L" -NoLogo -NoProfile -NonInteractive -ExecutionPolicy RemoteSigned -File " + quote(script) +
        L" -Action " + action + L" -Source " + quote(source) + L" -Workspace " + quote(root) +
        L" -ExpectedThumbprint " + OZERO_PUBLISHER + L" -ExpectedPackageManifestSha256 " + OZERO_MANIFEST_HASH +
        L" -Executable " + quote(executable) + L" -ExpectedBootstrapperSha256 " + bootstrapperHash +
        L" -ExpectedInstallSha256 " + OZERO_INSTALL_HASH + L" -ExpectedUpdateSha256 " + OZERO_UPDATE_HASH +
        L" -ExpectedUninstallSha256 " + OZERO_UNINSTALL_HASH + L" -ExpectedModuleSha256 " + OZERO_MODULE_HASH +
        L" -ExpectedScriptSha256 " + OZERO_SCRIPT_HASH;
    // Construct a complete allow-listed environment before the CLR starts.
    std::wstring environment;
    environmentItem(environment, L"COMSPEC", system + L"\\cmd.exe");
    environmentItem(environment, L"PATH", system);
    // Windows PowerShell checks PATHEXT even for icacls.exe and sc.exe in pipelines.
    environmentItem(environment, L"PATHEXT", L".EXE");
    environmentItem(environment, L"ProgramData", programData);
    environmentItem(environment, L"ProgramFiles", programFiles);
    environmentItem(environment, L"PSModulePath", system + L"\\WindowsPowerShell\\v1.0\\Modules");
    environmentItem(environment, L"SystemRoot", windows);
    environmentItem(environment, L"TEMP", root); environmentItem(environment, L"TMP", root);
    environmentItem(environment, L"windir", windows); environment.push_back(L'\0');
    STARTUPINFOW startup = {}; startup.cb = sizeof(startup); PROCESS_INFORMATION process = {};
    if (!CreateProcessW(powershell.c_str(), &command[0], nullptr, nullptr, FALSE, CREATE_UNICODE_ENVIRONMENT,
            &environment[0], root.c_str(), &startup, &process)) {
        throw std::runtime_error("Cannot start the system PowerShell (Win32 error " +
            std::to_string(GetLastError()) + ")");
    }
    Handle processHandle(process.hProcess), threadHandle(process.hThread);
    require(WaitForSingleObject(processHandle.handle, INFINITE) == WAIT_OBJECT_0, "Cannot wait for installer");
    DWORD code = 1; require(GetExitCodeProcess(processHandle.handle, &code), "Cannot read installer exit status");
    if (code != 0) {
        const std::wstring stage = readBootstrapStage(root);
        std::string message = "Child PowerShell exited with code " + std::to_string(code) +
            " at bootstrap stage: ";
        for (const wchar_t c : stage) message.push_back(static_cast<char>(c));
        message += "\r\n";
        DWORD written = 0; HANDLE error = GetStdHandle(STD_ERROR_HANDLE);
        if (error && error != INVALID_HANDLE_VALUE) WriteFile(error, message.data(), static_cast<DWORD>(message.size()), &written, nullptr);
    }
    return code;
}
void scheduleInstalledRemoval(const std::wstring& source) {
    const std::wstring expected = knownFolder(CSIDL_PROGRAM_FILES) + L"\\OzeroServiceSetup";
    require(_wcsicmp(source.c_str(), expected.c_str()) == 0,
        "Uninstall must run from the protected installed setup directory");
    SecurityApi acl;
    for (std::wstring path = source;;) {
        acl.check(path, path == source ? 0x500D0156u : 0x100D0040u);
        std::wstring next = parentOf(path);
        if (next == path) break;
        path = next;
    }
    const wchar_t* names[] = {L"Ozero-Service-Setup.exe", L"Invoke-ServiceBootstrap.ps1",
        L"uninstall-network-service.ps1", L"NetworkServicePackage.psm1", L"registration-state.txt"};
    bool found[5] = {};
    WIN32_FIND_DATAW entry = {};
    HANDLE search = FindFirstFileW((source + L"\\*").c_str(), &entry);
    require(search != INVALID_HANDLE_VALUE, "Cannot inspect installed setup files");
    bool valid = true;
    do {
        if (!wcscmp(entry.cFileName, L".") || !wcscmp(entry.cFileName, L"..")) continue;
        int match = -1;
        for (int i = 0; i < 5; ++i) if (_wcsicmp(entry.cFileName, names[i]) == 0) match = i;
        if (match < 0 || found[match] || (entry.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT))) {
            valid = false; break;
        }
        found[match] = true;
    } while (FindNextFileW(search, &entry));
    DWORD error = GetLastError(); FindClose(search);
    require(valid && error == ERROR_NO_MORE_FILES && found[0] && found[1] && found[2] && found[3] && found[4],
        "Installed setup contains missing, unknown, or redirected files; preserve it for inspection");
    for (const auto name : names) {
        require(MoveFileExW((source + L"\\" + name).c_str(), nullptr, MOVEFILE_DELAY_UNTIL_REBOOT),
            "Could not schedule all setup files for removal; a restart or manual repair is required");
    }
    require(MoveFileExW(source.c_str(), nullptr, MOVEFILE_DELAY_UNTIL_REBOOT),
        "Could not schedule the setup directory for removal; a restart or manual repair is required");
}
bool removeTree(const std::wstring& path) {
    WIN32_FIND_DATAW entry = {};
    HANDLE search = FindFirstFileW((path + L"\\*").c_str(), &entry);
    if (search != INVALID_HANDLE_VALUE) {
        do {
            if (!wcscmp(entry.cFileName, L".") || !wcscmp(entry.cFileName, L"..")) continue;
            std::wstring child = path + L"\\" + entry.cFileName;
            if (entry.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
                if (entry.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) { if (!RemoveDirectoryW(child.c_str())) { FindClose(search); return false; } }
                else if (!removeTree(child)) { FindClose(search); return false; }
            } else {
                SetFileAttributesW(child.c_str(), FILE_ATTRIBUTE_NORMAL);
                if (!DeleteFileW(child.c_str())) { FindClose(search); return false; }
            }
        } while (FindNextFileW(search, &entry));
        DWORD error = GetLastError(); FindClose(search); if (error != ERROR_NO_MORE_FILES) return false;
    } else if (GetLastError() != ERROR_FILE_NOT_FOUND) return false;
    return RemoveDirectoryW(path.c_str()) != FALSE;
}
}
int wmain(int argc, wchar_t** argv) {
    std::wstring root;
    try {
        require(SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_SYSTEM32), "Cannot restrict native library loading");
        std::wstring action = argc == 1 ? L"install" : argc == 2 ? argv[1] : L"";
        if (action == L"--install") action = L"install"; else if (action == L"--update") action = L"update";
        else if (action == L"--uninstall") action = L"uninstall";
        require(action == L"install" || action == L"update" || action == L"uninstall", "Choose --install, --update, or --uninstall");
        const std::wstring self = selfPath();
        Handle selfLock(CreateFileW(self.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
            FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr));
        require(selfLock.handle != INVALID_HANDLE_VALUE, "Cannot lock bootstrapper executable");
        BY_HANDLE_FILE_INFORMATION selfInfo = {};
        require(GetFileInformationByHandle(selfLock.handle, &selfInfo) &&
            !(selfInfo.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)), "Invalid bootstrapper executable");
        verifySelf(self);
        // Fail closed on concurrent setup operations, including a pre-created
        // object. Only this process owns the newly created mutex.
        SetLastError(ERROR_SUCCESS);
        Handle operationLock(CreateMutexW(nullptr, TRUE, L"Global\\OzeroServiceSetup-operation-v1"));
        DWORD mutexStatus = GetLastError();
        require(operationLock.handle && operationLock.handle != INVALID_HANDLE_VALUE && mutexStatus != ERROR_ALREADY_EXISTS,
            "Another setup operation is active or the operation lock is unavailable");
        const std::wstring bootstrapperHash = hashFile(self);
        const std::wstring source = parentOf(self);
        root = makeWorkspace(knownFolder(CSIDL_COMMON_APPDATA));
        const std::wstring script = root + L"\\Invoke-ServiceBootstrap.ps1";
        copyScript(source + L"\\Invoke-ServiceBootstrap.ps1", script);
        require(hashFile(script) == OZERO_SCRIPT_HASH, "Bootstrap script does not match the signed release");
        DWORD result = launch(action, source, root, self, bootstrapperHash);
        if (result == 0 && action == L"install" && readBootstrapStage(root, L"registration-status.txt") == L"unavailable") {
            const char message[] = "Apps & Features registration is unavailable.\r\n"
                "Run \"%ProgramFiles%\\OzeroServiceSetup\\Ozero-Service-Setup.exe\" --uninstall as administrator.\r\n";
            DWORD written = 0; HANDLE error = GetStdHandle(STD_ERROR_HANDLE);
            if (error && error != INVALID_HANDLE_VALUE) WriteFile(error, message, sizeof(message) - 1, &written, nullptr);
        }
        if (result == 0 && action == L"uninstall") {
            scheduleInstalledRemoval(source);
            result = launch(L"unregister", source, root, self, bootstrapperHash);
            if (result == 0) result = 3010; // ERROR_SUCCESS_REBOOT_REQUIRED
        }
        if (!removeTree(root)) { root.clear(); throw Failure("Could not remove protected installer workspace"); }
        root.clear(); return static_cast<int>(result);
    } catch (const std::exception& failure) {
        std::string message = std::string("Ozero installation failed: ") + failure.what() + "\r\n";
        DWORD written = 0; HANDLE error = GetStdHandle(STD_ERROR_HANDLE);
        if (error && error != INVALID_HANDLE_VALUE) WriteFile(error, message.data(), static_cast<DWORD>(message.size()), &written, nullptr);
        if (!root.empty()) removeTree(root);
        return 1;
    }
}
