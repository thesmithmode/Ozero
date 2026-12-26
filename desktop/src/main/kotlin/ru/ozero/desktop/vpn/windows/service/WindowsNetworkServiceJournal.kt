package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32Util
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsRecoveryJournal
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsRecord
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot
import ru.ozero.desktop.vpn.routing.validate
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.UserPrincipal
import java.time.Instant
import java.util.UUID
import ru.ozero.desktop.vpn.windows.JnaWindowsLibrary
import ru.ozero.desktop.vpn.windows.WindowsLibraryCalls
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

internal fun assignFreshWindowsJournalFileOwner(
    temporary: Path,
    protectedDirectory: Path,
    protectedDirectoryOwner: UserPrincipal,
    expectedSystemOwner: UserPrincipal,
    verifyNotReparse: (Path) -> Unit,
    setOwner: (Path, UserPrincipal) -> Unit,
) {
    require(sameWindowsPrincipal(protectedDirectoryOwner, expectedSystemOwner)) {
        "Windows service journal owner must be LocalSystem"
    }
    require(temporary.toAbsolutePath().normalize().parent == protectedDirectory.toAbsolutePath().normalize()) {
        "Windows service journal temporary file escaped its protected directory"
    }
    require(Files.isRegularFile(temporary, LinkOption.NOFOLLOW_LINKS)) {
        "Windows service journal temporary path is not a regular file"
    }
    verifyNotReparse(temporary)
    setOwner(temporary, expectedSystemOwner)
}

internal const val LOCAL_SYSTEM_SID = "S-1-5-18"
internal const val LOCAL_ADMINISTRATORS_SID = "S-1-5-32-544"
internal const val WINDOWS_INVALID_FILE_ATTRIBUTES = -1
internal const val WINDOWS_FILE_ATTRIBUTE_REPARSE_POINT = 0x400

internal fun requireWindowsJournalPathAttributes(attributes: Int) {
    require(
        attributes != WINDOWS_INVALID_FILE_ATTRIBUTES &&
            attributes and WINDOWS_FILE_ATTRIBUTE_REPARSE_POINT == 0,
    ) {
        "Windows service recovery path contains a reparse point or inaccessible directory"
    }
}

internal fun sameWindowsPrincipal(actual: UserPrincipal, expected: UserPrincipal): Boolean = actual == expected

internal fun validateWindowsJournalWriteAcl(
    entries: List<java.nio.file.attribute.AclEntry>,
    systemPrincipal: UserPrincipal,
    administratorsPrincipal: UserPrincipal,
) {
    val writePermissions = setOf(
        AclEntryPermission.WRITE_DATA,
        AclEntryPermission.APPEND_DATA,
        AclEntryPermission.WRITE_ATTRIBUTES,
        AclEntryPermission.WRITE_ACL,
        AclEntryPermission.WRITE_OWNER,
        AclEntryPermission.DELETE,
        AclEntryPermission.DELETE_CHILD,
    )
    entries.forEach { entry ->
        if (entry.permissions().any(writePermissions::contains)) {
            val principal = entry.principal()
            require(
                sameWindowsPrincipal(principal, systemPrincipal) ||
                    sameWindowsPrincipal(principal, administratorsPrincipal),
            ) {
                "Windows service recovery path grants writes outside LocalSystem and Administrators"
            }
        }
    }
}

internal fun deleteFreshWindowsJournalTemporary(temporary: Path, createdByOperation: Boolean) {
    if (createdByOperation) Files.deleteIfExists(temporary)
}

/** Supplies the Windows security facts needed to validate journal paths and ACLs. */
internal interface WindowsNetworkServiceJournalSecurity {
    fun programDataDirectory(): Path
    fun verifyNotReparsePoint(path: Path)
    fun owner(path: Path): UserPrincipal
    fun aclEntries(path: Path): List<java.nio.file.attribute.AclEntry>
    fun systemPrincipal(): UserPrincipal
    fun administratorsPrincipal(): UserPrincipal
    fun setOwner(path: Path, owner: UserPrincipal)
}

internal class NativeWindowsNetworkServiceJournalSecurity(
    private val environment: (String) -> String? = System::getenv,
    private val kernel: () -> WindowsLibraryCalls = { JnaWindowsLibrary(WindowsSystemLibraries.kernel32) },
    private val accountBySid: (String) -> Advapi32Util.Account = Advapi32Util::getAccountBySid,
    private val principalByName: (String) -> UserPrincipal = {
        FileSystems.getDefault().userPrincipalLookupService.lookupPrincipalByName(it)
    },
    private val aclView: (Path) -> AclFileAttributeView? = {
        Files.getFileAttributeView(it, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
    },
) : WindowsNetworkServiceJournalSecurity {
    fun serviceDirectory(): Path {
        val programData = environment("ProgramData")
            ?: throw IllegalStateException("ProgramData is required for the Windows network service")
        return Path.of(programData, "Ozero", "NetworkService")
    }

    override fun programDataDirectory(): Path = Path.of(
        environment("ProgramData") ?: throw IllegalStateException("ProgramData is required for recovery state"),
    ).toAbsolutePath().normalize()

    override fun verifyNotReparsePoint(path: Path) {
        val value = kernel().int("GetFileAttributesW", WString(path.toString()))
        requireWindowsJournalPathAttributes(value)
    }

    override fun owner(path: Path): UserPrincipal = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)

    override fun aclEntries(path: Path): List<java.nio.file.attribute.AclEntry> {
        val view = aclView(path)
            ?: throw IllegalStateException("Windows service recovery ACL could not be inspected")
        return view.acl
    }

    override fun systemPrincipal(): UserPrincipal = resolveWellKnownWindowsPrincipal(LOCAL_SYSTEM_SID)

    override fun administratorsPrincipal(): UserPrincipal =
        resolveWellKnownWindowsPrincipal(LOCAL_ADMINISTRATORS_SID)

    override fun setOwner(path: Path, owner: UserPrincipal) {
        Files.setOwner(path, owner)
    }

    private fun resolveWellKnownWindowsPrincipal(sid: String): UserPrincipal {
        val account = accountBySid(sid)
        require(account.sidString.equals(sid, ignoreCase = true)) {
            "Windows well-known principal SID lookup returned an unexpected identity"
        }
        val accountName = checkNotNull(account.fqn)
        return principalByName(accountName)
    }
}

/** Fixed ProgramData journals. Directory ACLs are installed by the elevated package scripts. */
internal class WindowsNetworkServiceJournal private constructor(
    private val directory: Path,
    private val enforceWindowsAcl: Boolean,
    private val security: WindowsNetworkServiceJournalSecurity,
    private val forceJournal: (FileChannel) -> Unit = { it.force(true) },
) :
    WindowsRecoverableNetworkLeaseJournal,
    WindowsDnsRecoveryJournal,
    WindowsWarpTunnelJournal,
    WindowsFailureJournal {

    constructor() : this(NativeWindowsNetworkServiceJournalSecurity())
    private constructor(native: NativeWindowsNetworkServiceJournalSecurity) :
        this(native.serviceDirectory(), true, native)
    internal constructor(directory: Path) : this(directory, false, NativeWindowsNetworkServiceJournalSecurity())
    internal constructor(directory: Path, forceJournal: (FileChannel) -> Unit) :
        this(directory, false, NativeWindowsNetworkServiceJournalSecurity(), forceJournal)
    internal constructor(directory: Path, security: WindowsNetworkServiceJournalSecurity) :
        this(directory, true, security)

    private val leaseFile = directory.resolve("network-lease.bin")
    private val warpLeaseFile = directory.resolve("warp-lease.bin")
    private val dnsFile = directory.resolve("dns-recovery.bin")
    private val diagnosticFile = directory.resolve("service-diagnostics.log")
    private val previousDiagnosticFile = directory.resolve("service-diagnostics.previous.log")
    private val startupStageFile = directory.resolve("startup-stage.txt")
    private val warpStartupTraceFile = directory.resolve("warp-startup-stage.txt")
    private val healthRpcTraceFile = directory.resolve("health-rpc.trace")
    private val lock = Any()
    private val diagnosticRateLimit = mutableMapOf<String, Long>()
    private val localSystemPrincipal by lazy { security.systemPrincipal() }
    private val localAdministratorsPrincipal by lazy { security.administratorsPrincipal() }

    override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = synchronized(lock) {
        require(ownerSid.matches(Regex("S-1-(?:[0-9]+-)+[0-9]+"))) { "Invalid Windows owner SID" }
        require(!Files.exists(leaseFile)) { "Unrecovered Windows lease journal already exists" }
        val request = WindowsNetworkBrokerProtocol.Request.Start(UUID.randomUUID(), leaseId, plan)
        val payload = WindowsNetworkBrokerProtocol.encode(request)
        writeAtomically(leaseFile) { out ->
            out.writeInt(LEASE_MAGIC)
            out.writeByte(PENDING)
            out.writeUTF(ownerSid)
            out.writeInt(payload.size)
            out.write(payload)
        }
    }

    override fun markActive(leaseId: UUID) = synchronized(lock) {
        val record = readLease() ?: error("Windows lease journal disappeared before activation")
        require(record.leaseId == leaseId) { "Windows lease journal identity changed" }
        writeAtomically(leaseFile) { out ->
            out.writeInt(LEASE_MAGIC)
            out.writeByte(ACTIVE)
            out.writeUTF(record.ownerSid)
            out.writeInt(record.payload.size)
            out.write(record.payload)
        }
    }

    override fun clear(leaseId: UUID) = synchronized(lock) {
        val record = readLease() ?: return@synchronized
        require(record.leaseId == leaseId) { "Cannot clear a different Windows lease journal" }
        Files.delete(leaseFile)
    }

    override fun clearRecovered(): Unit = synchronized(lock) {
        Files.deleteIfExists(leaseFile)
        Unit
    }

    override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = synchronized(lock) {
        persistWarpPending(leaseId, ownerSid, tunnelName) {}
    }

    override fun persistWarpPending(
        leaseId: UUID,
        ownerSid: String,
        tunnelName: String,
        onStage: (WindowsWarpStartupStage) -> Unit,
    ) = synchronized(lock) {
        fun report(stage: WindowsWarpStartupStage) {
            runCatching { onStage(stage) }
        }
        report(WindowsWarpStartupStage.PENDING_JOURNAL_STARTED)
        require(ownerSid.matches(Regex("S-1-(?:[0-9]+-)+[0-9]+"))) { "Invalid Windows owner SID" }
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) { "Invalid service-owned WARP tunnel identity" }
        require(!Files.exists(warpLeaseFile)) { "Unrecovered Windows WARP tunnel journal already exists" }
        writeAtomically(warpLeaseFile, onStage) { out ->
            out.writeInt(WARP_LEASE_MAGIC)
            out.writeByte(PENDING)
            out.writeUTF(ownerSid)
            out.writeLong(leaseId.mostSignificantBits)
            out.writeLong(leaseId.leastSignificantBits)
            out.writeUTF(tunnelName)
        }
        report(WindowsWarpStartupStage.PENDING_JOURNALED)
    }

    override fun markWarpActive(leaseId: UUID) = synchronized(lock) {
        val record = readWarpLease() ?: error("Windows WARP tunnel journal disappeared before activation")
        require(record.leaseId == leaseId) { "Windows WARP tunnel journal identity changed" }
        writeAtomically(warpLeaseFile) { out ->
            out.writeInt(WARP_LEASE_MAGIC)
            out.writeByte(ACTIVE)
            out.writeUTF(record.ownerSid)
            out.writeLong(record.leaseId.mostSignificantBits)
            out.writeLong(record.leaseId.leastSignificantBits)
            out.writeUTF(record.tunnelName)
        }
    }

    override fun clearWarp(leaseId: UUID) = synchronized(lock) {
        val record = readWarpLease() ?: return@synchronized
        require(record.leaseId == leaseId) { "Cannot clear a different Windows WARP tunnel journal" }
        Files.delete(warpLeaseFile)
    }

    override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = synchronized(lock) {
        val record = readWarpLease() ?: return@synchronized
        // Uninstall uses only the service-owned identity; private profile material is not journaled.
        backend.recover(record.tunnelName)
        Files.delete(warpLeaseFile)
    }

    override fun recordOwned(record: WindowsDnsRecord) = synchronized(lock) {
        require(record.owner.index > 0 && record.owner.name.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}")))
        require(record.owner.guid == java.util.UUID.fromString(record.owner.guid).toString())
        require(record.previousModeKnown) { "Windows DNS assignment mode is unknown" }
        record.previous.validate()
        record.desired.validate()
        require(!Files.exists(dnsFile, LinkOption.NOFOLLOW_LINKS)) { "Unrecovered Windows DNS journal already exists" }
        writeAtomically(dnsFile) { out ->
            out.writeInt(DNS_MODE_MAGIC)
            out.writeInt(record.owner.index)
            out.writeUTF(record.owner.guid)
            out.writeUTF(record.owner.name)
            writeList(out, record.previous.ipv4)
            writeList(out, record.previous.ipv6)
            writeList(out, record.desired.ipv4)
            writeList(out, record.desired.ipv6)
            out.writeByte(dnsModeBits(record.previous) or (dnsModeBits(record.desired) shl 2))
        }
    }

    override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot): Unit =
        throw UnsupportedOperationException("DNS journal requires a tunnel owner")

    override fun clearAfterRestore(interfaceIndex: Int) = synchronized(lock) {
        val record = readDns() ?: return@synchronized
        require(record.owner.index == interfaceIndex) { "DNS recovery interface identity changed" }
        Files.delete(dnsFile)
    }

    override fun recover(backend: WindowsDnsBackend) = synchronized(lock) {
        if (archiveLegacyDns()) return@synchronized
        val record = readDns() ?: return@synchronized
        if (!backend.isGone(record.owner)) {
            check(record.previousModeKnown) { "Old DNS journal lacks assignment mode; settings were left untouched" }
            backend.restore(record)
            check(backend.snapshot(record.owner.index).sameConfiguration(record.previous)) {
                "Windows DNS recovery did not restore the journaled settings exactly"
            }
        }
        Files.delete(dnsFile)
    }

    override fun recordFailure(category: String, failure: Throwable): Unit = synchronized(lock) {
        require(category.matches(Regex("[A-Z_]{1,32}"))) { "Invalid diagnostic category" }
        val now = System.currentTimeMillis()
        if (now - (diagnosticRateLimit[category] ?: 0L) < DIAGNOSTIC_RATE_LIMIT_MILLIS) return@synchronized
        appendDiagnostic(renderFailure(category, failure).take(MAX_DIAGNOSTIC_RECORD_CHARS))
        diagnosticRateLimit[category] = now
        Unit
    }

    /** Starts a fresh bounded trace for the current broker process; no permissions are changed. */
    fun beginHealthRpcTrace(): Unit = synchronized(lock) {
        requireProtectedPath(healthRpcTraceFile)
        Files.writeString(
            healthRpcTraceFile,
            "",
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        requireProtectedPath(healthRpcTraceFile)
        Unit
    }

    /** Stores fixed stage names and opaque correlation IDs only; request payloads and errors are never recorded. */
    fun recordHealthRpcTrace(
        connectionId: UUID,
        clientProcessId: Int?,
        requestId: UUID?,
        stage: String,
    ): Unit = synchronized(lock) {
        require(stage in HEALTH_RPC_STAGES) { "Invalid Windows health RPC trace stage" }
        require(clientProcessId == null || clientProcessId > 0) { "Invalid Windows pipe client process ID" }
        requireProtectedPath(healthRpcTraceFile)
        val line = "${Instant.now()} connection=$connectionId clientPid=${clientProcessId ?: "-"} " +
            "requestId=${requestId ?: "-"} stage=$stage${System.lineSeparator()}"
        val lineBytes = line.toByteArray(Charsets.UTF_8).size
        val currentBytes = if (Files.exists(healthRpcTraceFile)) Files.size(healthRpcTraceFile) else 0L
        if (currentBytes + lineBytes <= MAX_HEALTH_RPC_TRACE_BYTES) {
            Files.writeString(
                healthRpcTraceFile,
                line,
                Charsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
            requireProtectedPath(healthRpcTraceFile)
        }
        Unit
    }

    /** Records a bounded recovery breadcrumb before and after each security-sensitive startup step. */
    fun recordStartupStage(stage: String): Unit = synchronized(lock) {
        require(stage in STARTUP_STAGES) { "Invalid Windows service startup stage" }
        requireProtectedPath(startupStageFile)
        Files.writeString(
            startupStageFile,
            "${Instant.now()} $stage\n",
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        requireProtectedPath(startupStageFile)
        Unit
    }

    override fun beginWarpStartupTrace(): Unit = synchronized(lock) {
        requireProtectedPath(warpStartupTraceFile)
        writeAtomically(warpStartupTraceFile) {}
        requireProtectedPath(warpStartupTraceFile)
        Unit
    }

    override fun recordWarpStartupStage(stage: WindowsWarpStartupStage): Unit = synchronized(lock) {
        requireProtectedPath(directory)
        requireProtectedPath(warpStartupTraceFile)
        val line = stage.code + System.lineSeparator()
        val lineBytes = line.toByteArray(Charsets.UTF_8).size
        val currentBytes = if (Files.exists(warpStartupTraceFile)) Files.size(warpStartupTraceFile) else 0L
        if (currentBytes + lineBytes <= MAX_WARP_STARTUP_TRACE_BYTES) {
            Files.writeString(
                warpStartupTraceFile,
                line,
                Charsets.UTF_8,
                StandardOpenOption.APPEND,
                StandardOpenOption.WRITE,
            )
            requireProtectedPath(warpStartupTraceFile)
        }
        Unit
    }

    private fun appendDiagnostic(rendered: String) {
        requireProtectedPath(diagnosticFile)
        val bytes = rendered.toByteArray(Charsets.UTF_8)
        val currentSize = if (Files.exists(diagnosticFile)) Files.size(diagnosticFile) else 0L
        if (currentSize + bytes.size > MAX_DIAGNOSTIC_FILE_BYTES) {
            requireProtectedPath(previousDiagnosticFile)
            Files.move(
                diagnosticFile,
                previousDiagnosticFile,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        requireProtectedPath(diagnosticFile)
        if (Files.exists(diagnosticFile)) {
            Files.write(diagnosticFile, bytes, StandardOpenOption.APPEND)
        } else {
            writeAtomically(diagnosticFile) { it.write(bytes) }
        }
    }

    private fun renderFailure(category: String, failure: Throwable): String = buildString {
        append(Instant.now())
        append(" ")
        append(category)
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        val causes = mutableListOf<Throwable>()
        var current: Throwable? = failure
        while (current != null && causes.size < MAX_DIAGNOSTIC_CAUSES && seen.add(current)) {
            causes += current
            current = current.cause
        }
        val suppressed = mutableListOf<Throwable>()
        val pending = java.util.ArrayDeque<Throwable>()
        causes.forEach { item -> item.suppressed.take(MAX_DIAGNOSTIC_SUPPRESSED).forEach(pending::addLast) }
        while (pending.isNotEmpty() && suppressed.size < MAX_DIAGNOSTIC_SUPPRESSED) {
            val item = pending.removeFirst()
            if (!seen.add(item)) continue
            suppressed += item
            item.cause?.let(pending::addLast)
            item.suppressed.take(MAX_DIAGNOSTIC_SUPPRESSED).forEach(pending::addLast)
        }
        // Emit all bounded messages first so long stacks cannot hide rollback failures.
        (causes.map { false to it } + suppressed.map { true to it }).forEach { (isSuppressed, item) ->
            append("\n")
            if (isSuppressed) append("Suppressed: ")
            append(item.javaClass.name.take(128))
            append(": ")
            append(sanitize(item.message.orEmpty()).take(MAX_DIAGNOSTIC_MESSAGE_CHARS))
        }
        (causes + suppressed).forEachIndexed { index, item ->
            append("\n  stack ")
            append(index + 1)
            item.stackTrace.take(MAX_DIAGNOSTIC_STACK_FRAMES).forEach { frame ->
                append("\n  at ")
                append(frame.className.take(96))
                append(".")
                append(frame.methodName.take(96))
                append("(")
                append(frame.fileName?.substringAfterLast('\\')?.substringAfterLast('/')?.take(128) ?: "?")
                append(":")
                append(frame.lineNumber)
                append(")")
            }
        }
        append("\n")
    }

    private fun sanitize(value: String): String = value
        .replace(SECRET_ASSIGNMENT, "$1=<redacted>")
        .replace(URI_LITERAL, "<uri-redacted>")
        .replace(WINDOWS_PATH, "<path-redacted>")
        .replace(Regex("[\\r\\n\\t]+"), " ")

    private data class LeaseRecord(val ownerSid: String, val leaseId: UUID, val payload: ByteArray)
    private data class WarpLeaseRecord(val ownerSid: String, val leaseId: UUID, val tunnelName: String)

    private fun readWarpLease(): WarpLeaseRecord? {
        if (!Files.exists(warpLeaseFile)) return null
        val input = DataInputStream(ByteArrayInputStream(readBounded(warpLeaseFile)))
        require(input.readInt() == WARP_LEASE_MAGIC) { "Invalid Windows WARP tunnel journal" }
        require(input.readUnsignedByte() in PENDING..ACTIVE) { "Invalid Windows WARP tunnel journal state" }
        val ownerSid = input.readUTF()
        require(ownerSid.matches(Regex("S-1-(?:[0-9]+-)+[0-9]+"))) { "Invalid Windows WARP owner SID" }
        val leaseId = UUID(input.readLong(), input.readLong())
        val tunnelName = input.readUTF()
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) { "Invalid Windows WARP tunnel identity" }
        require(input.available() == 0) { "Trailing data in Windows WARP tunnel journal" }
        return WarpLeaseRecord(ownerSid, leaseId, tunnelName)
    }

    private fun readLease(): LeaseRecord? {
        if (!Files.exists(leaseFile)) return null
        val bytes = readBounded(leaseFile)
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readInt() == LEASE_MAGIC) { "Invalid Windows lease journal" }
        require(input.readUnsignedByte() in PENDING..ACTIVE) { "Invalid Windows lease journal state" }
        val ownerSid = input.readUTF()
        require(ownerSid.matches(Regex("S-1-(?:[0-9]+-)+[0-9]+"))) { "Invalid Windows journal owner SID" }
        val size = input.readInt()
        require(size in 1..WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES) { "Invalid Windows journal request size" }
        val payload = ByteArray(size).also(input::readFully)
        require(input.available() == 0) { "Trailing data in Windows lease journal" }
        val request = WindowsNetworkBrokerProtocol.decodeRequest(payload)
        require(request is WindowsNetworkBrokerProtocol.Request.Start) { "Invalid journaled operation" }
        return LeaseRecord(ownerSid, request.leaseId, payload)
    }

    /** Preserve old records for diagnosis without applying index-only settings to an unknown adapter. */
    private fun archiveLegacyDns(): Boolean {
        if (!Files.exists(dnsFile)) return false
        val input = DataInputStream(ByteArrayInputStream(readBounded(dnsFile)))
        if (input.readInt() != DNS_MAGIC) return false
        require(input.readInt() > 0) { "Invalid legacy DNS interface" }
        readList(input)
        readList(input)
        require(input.available() == 0) { "Trailing legacy DNS journal data" }
        requireProtectedPath(directory)
        requireProtectedPath(dnsFile)
        val archive = directory.resolve("dns-recovery-legacy-${UUID.randomUUID()}.bin")
        Files.move(dnsFile, archive, StandardCopyOption.ATOMIC_MOVE)
        runCatching {
            recordFailure("DNS_LEGACY", IllegalStateException("Legacy DNS journal archived without applying settings"))
        }
        return true
    }

    private fun dnsModeBits(snapshot: WindowsDnsSnapshot): Int =
        (if (snapshot.ipv4Automatic) 1 else 0) or (if (snapshot.ipv6Automatic) 2 else 0)

    private fun readDns(): WindowsDnsRecord? {
        if (!Files.exists(dnsFile)) return null
        val input = DataInputStream(ByteArrayInputStream(readBounded(dnsFile)))
        val magic = input.readInt()
        require(magic == DNS_MODE_MAGIC || magic == DNS_OWNED_MAGIC) {
            "Legacy or invalid DNS journal lacks adapter ownership"
        }
        val index = input.readInt()
        val guid = input.readUTF()
        val name = input.readUTF()
        require(
            index > 0 &&
                guid == java.util.UUID.fromString(guid).toString() &&
                name.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}")),
        ) { "Invalid Windows DNS recovery owner" }
        val previous = WindowsDnsSnapshot(readList(input), readList(input))
        val desired = WindowsDnsSnapshot(readList(input), readList(input))
        val modes = if (magic == DNS_MODE_MAGIC) input.readUnsignedByte().also { require(it in 0..15) } else null
        require(input.available() == 0) { "Trailing data in Windows DNS recovery journal" }
        fun withModes(snapshot: WindowsDnsSnapshot, mask: Int?): WindowsDnsSnapshot {
            val decoded = if (mask == null) {
                snapshot
            } else {
                snapshot.copy(ipv4Automatic = (mask and 1) != 0, ipv6Automatic = (mask and 2) != 0)
            }
            decoded.validate()
            return decoded
        }
        return WindowsDnsRecord(
            WindowsDnsOwner(index, guid, name), withModes(previous, modes), withModes(desired, modes?.ushr(2)),
            previousModeKnown = modes != null || (previous.ipv4.isEmpty() && previous.ipv6.isEmpty()),
        )
    }

    private fun readBounded(path: Path): ByteArray {
        requireProtectedPath(path)
        require(!Files.isSymbolicLink(directory) && !Files.isSymbolicLink(path)) {
            "Windows service journal must not be a symbolic link"
        }
        require(Files.isRegularFile(path)) { "Windows service journal is not a regular file" }
        val size = Files.size(path)
        require(size in 1..MAX_JOURNAL_BYTES.toLong()) { "Windows service journal size is invalid" }
        return Files.readAllBytes(path)
    }

    private fun writeAtomically(
        path: Path,
        onStage: (WindowsWarpStartupStage) -> Unit = {},
        writer: (DataOutputStream) -> Unit,
    ) {
        fun report(stage: WindowsWarpStartupStage) {
            runCatching { onStage(stage) }
        }
        requireProtectedPath(directory)
        require(!Files.isSymbolicLink(directory) && !Files.isSymbolicLink(path)) {
            "Windows service journal must not be a symbolic link"
        }
        report(WindowsWarpStartupStage.PENDING_JOURNAL_TARGET_VALIDATED)
        val verifiedSystemOwners = if (enforceWindowsAcl) {
            val expectedOwner = localSystemPrincipal
            val directoryOwner = security.owner(directory)
            require(sameWindowsPrincipal(directoryOwner, expectedOwner)) {
                "Windows service journal directory is not owned by LocalSystem"
            }
            directoryOwner to expectedOwner
        } else {
            null
        }
        val temporary = directory.resolve(".${path.fileName}.${UUID.randomUUID()}.tmp")
        var temporaryCreated = false
        try {
            FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                temporaryCreated = true
                report(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_CREATED)
                val output = DataOutputStream(Channels.newOutputStream(channel))
                writer(output)
                output.flush()
                forceJournal(channel)
            }
            report(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WRITTEN)
            if (verifiedSystemOwners != null) {
                report(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_ASSIGN_STARTED)
                assignFreshWindowsJournalFileOwner(
                    temporary,
                    directory,
                    verifiedSystemOwners.first,
                    verifiedSystemOwners.second,
                    security::verifyNotReparsePoint,
                    security::setOwner,
                )
            }
            requireProtectedPath(temporary, onStage)
            report(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_VALIDATED)
            require(Files.size(temporary) <= MAX_JOURNAL_BYTES) { "Windows service journal is too large" }
            report(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_SIZED)
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            deleteFreshWindowsJournalTemporary(temporary, temporaryCreated)
        }
    }

    private fun requireProtectedPath(
        target: Path,
        onCheck: ((WindowsWarpStartupStage) -> Unit)? = null,
    ) {
        fun report(stage: WindowsWarpStartupStage) {
            runCatching { onCheck?.invoke(stage) }
        }
        if (!enforceWindowsAcl) return
        val programData = security.programDataDirectory().toAbsolutePath().normalize()
        val normalized = target.toAbsolutePath().normalize()
        require(normalized.startsWith(programData)) { "Windows service recovery state escaped ProgramData" }
        val protectedBoundary = programData.resolve("Ozero")
        var current: Path? = if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) normalized else normalized.parent
        report(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WITHIN_PROGRAMDATA)
        while (current != null && current.startsWith(programData)) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                security.verifyNotReparsePoint(current)
                if (current == normalized) report(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_REPARSE_VALIDATED)
                if (current == protectedBoundary || current == directory || current == normalized) {
                    verifySystemOnlyWriteAcl(
                        current,
                        if (current == normalized) ::report else null,
                    )
                }
            }
            if (current == programData) break
            current = current.parent
        }
    }

    private fun verifySystemOnlyWriteAcl(
        path: Path,
        onCheck: ((WindowsWarpStartupStage) -> Unit)? = null,
    ) {
        val acl = security.aclEntries(path)
        onCheck?.invoke(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_ACL_VIEW_AVAILABLE)
        val owner = security.owner(path)
        onCheck?.invoke(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_READ)
        require(sameWindowsPrincipal(owner, localSystemPrincipal)) {
            "Windows service recovery path is not owned by LocalSystem"
        }
        onCheck?.invoke(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_VALIDATED)
        validateWindowsJournalWriteAcl(acl, localSystemPrincipal, localAdministratorsPrincipal)
        onCheck?.invoke(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WRITE_ACL_VALIDATED)
    }

    private fun writeList(out: DataOutputStream, values: List<String>) {
        require(values.size <= RoutePlan.MAX_DNS_SERVERS) { "Too many journaled DNS addresses" }
        out.writeByte(values.size)
        values.forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            require(bytes.size <= 64 && '\u0000' !in value) { "Invalid journaled DNS address" }
            out.writeByte(bytes.size)
            out.write(bytes)
        }
    }

    private fun readList(input: DataInputStream): List<String> {
        val count = input.readUnsignedByte()
        require(count <= RoutePlan.MAX_DNS_SERVERS) { "Too many journaled DNS addresses" }
        return List(count) {
            val size = input.readUnsignedByte()
            require(size in 1..64) { "Invalid journaled DNS address length" }
            val bytes = ByteArray(size).also(input::readFully)
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString().also {
                require('\u0000' !in it) { "Invalid journaled DNS address" }
            }
        }
    }

    companion object {
        private const val MAX_HEALTH_RPC_TRACE_BYTES = 64 * 1024L
        private val HEALTH_RPC_STAGES = setOf(
            "caller-discovery-entered",
            "caller-discovery-complete",
            "caller-discovery-missing",
            "pipe-create-entered",
            "pipe-created",
            "client-connected",
            "client-process-identified",
            "blocking-mode-reset-entered",
            "blocking-mode-reset-complete",
            "authentication-entered",
            "authentication-complete",
            "frame-length-read-entered",
            "frame-read-entered",
            "health-request-decoded",
            "request-handler-entered",
            "request-handler-complete",
            "request-handler-failed",
            "response-write-entered",
            "response-written",
            "response-flush-entered",
            "response-flush-complete",
            "pipe-closed",
        )
        private const val LEASE_MAGIC = 0x4f5a4c31
        private const val WARP_LEASE_MAGIC = 0x4f5a5731
        private const val DNS_MODE_MAGIC = 0x4f5a4433
        private const val DNS_OWNED_MAGIC = 0x4f5a4432
        private const val DNS_MAGIC = 0x4f5a4431
        private const val PENDING = 1
        private const val ACTIVE = 2
        private const val MAX_JOURNAL_BYTES = 128 * 1024
        private const val MAX_DIAGNOSTIC_FILE_BYTES = 1024 * 1024L
        private const val MAX_DIAGNOSTIC_RECORD_CHARS = 12 * 1024
        private const val MAX_WARP_STARTUP_TRACE_BYTES = 4 * 1024L
        private const val MAX_DIAGNOSTIC_MESSAGE_CHARS = 512
        private const val MAX_DIAGNOSTIC_STACK_FRAMES = 12
        private const val MAX_DIAGNOSTIC_CAUSES = 4
        private const val MAX_DIAGNOSTIC_SUPPRESSED = 4
        private const val DIAGNOSTIC_RATE_LIMIT_MILLIS = 30_000L
        private val STARTUP_STAGES = WindowsPacketStartupStage.entries.map { it.name }.toSet() + setOf(
            "SERVICE_STARTING",
            "HEV_RECOVERY_BEGIN",
            "HEV_RECOVERY_COMPLETE",
            "WARP_RECOVERY_BEGIN",
            "WARP_RECOVERY_COMPLETE",
            "NETWORK_RECOVERY_BEGIN",
            "NETWORK_RECOVERY_COMPLETE",
        )
        private val SECRET_ASSIGNMENT = Regex(
            "(?i)\\b(token|password|credential|secret|private[-_]?key|config|payload)\\b\\s*[:=]\\s*[^\\s,;]+",
        )
        private val URI_LITERAL = Regex("(?i)\\b(?:https?|socks5|wss?)://[^\\s]+")
        private val WINDOWS_PATH = Regex("(?i)\\b[A-Z]:\\\\(?:[^\\s\\\\]+\\\\)*[^\\s,;]+")
    }
}
