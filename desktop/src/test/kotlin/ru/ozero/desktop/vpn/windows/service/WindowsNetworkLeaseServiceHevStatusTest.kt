package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WindowsNetworkLeaseServiceHevStatusTest {
    private val caller = WindowsPipeCaller("S-1-5-21-12-34-56-1001", 3, 812, local = true)

    @Test
    fun `running HEV status is null and foreign caller cannot query the owned process`() {
        val events = mutableListOf<String>()
        var diagnosticReads = 0
        val service = service(
            events = events,
            exitCode = null,
            diagnostic = {
                diagnosticReads++
                "still running"
            },
        )
        val request = startRequest()
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV)
        }
        service.startHev(caller, request)

        assertNull(service.hevExitCode(caller, request.leaseId))
        assertEquals(request.interfaceName, service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV))
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.WARP)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.verifyLease(caller, UUID.randomUUID(), WindowsVerifiedLeaseKind.HEV)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.hevExitCode(caller.copy(userSid = "S-1-5-21-12-34-56-1002"), request.leaseId)
        }

        assertEquals(0, diagnosticReads)
        assertEquals(listOf("journal-pending", "process-start", "routes-active", "journal-active"), events)
        service.stop(caller, request.leaseId)
        assertNull(service.hevExitCode(caller, request.leaseId))
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV)
        }
    }

    @Test
    fun `exited HEV status records only the bounded diagnostic tail without ending the lease`() {
        val events = mutableListOf<String>()
        val failures = mutableListOf<Pair<String, String>>()
        val service = service(
            events = events,
            exitCode = 23,
            diagnostic = { "x".repeat(5_000) + "tail-marker" },
            failureRecorder = { category, failure -> failures += category to failure.message.orEmpty() },
        )
        val request = startRequest()
        service.startHev(caller, request)
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV)
        }
        val beforeRead = events.toList()

        assertEquals(23, service.hevExitCode(caller, request.leaseId))

        assertEquals(beforeRead, events)
        assertEquals(1, failures.size)
        assertEquals("HEV_NATIVE", failures.single().first)
        val detail = failures.single().second.substringAfter("; native output: ")
        assertEquals(4_096, detail.length)
        assertTrue(detail.endsWith("tail-marker"))

        service.stop(caller, request.leaseId)
        assertEquals(listOf("process-close", "routes-close", "journal-clear"), events.takeLast(3))
    }

    @Test
    fun `nested HEV startup is rejected and exit remains observable without a diagnostic journal`() {
        val events = mutableListOf<String>()
        val request = startRequest()
        lateinit var service: WindowsNetworkLeaseService
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "pending"
                assertThrows(IllegalStateException::class.java) { service.startHev(caller, startRequest()) }
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                assertEquals(request.leaseId, leaseId)
                events += "clear"
            }
        }
        service = service(events, 71, { "exit" }, journalOverride = journal)
        service.startHev(caller, request)
        assertEquals(71, service.hevExitCode(caller, request.leaseId))
        service.stopForServiceShutdown()
        assertEquals(
            listOf("pending", "process-start", "routes-active", "active", "process-close", "routes-close", "clear"),
            events,
        )
    }

    @Test
    fun `protected HEV pipe loss retains guard for same owner and death triggers cleanup`() {
        val events = mutableListOf<String>()
        val owner = FakeAutoOwner()
        val service = protectedService(events, owner)
        val request = startRequest().copy(autoProtected = true)
        service.startHev(caller, request)
        service.releaseAfterPipeDisconnect(caller)
        service.retryDisconnectedOwnerCleanup()
        assertTrue("process-close" !in events)
        assertThrows(IllegalArgumentException::class.java) {
            service.transferHevToGuard(caller.copy(processId = 999), request.leaseId)
        }
        service.transferHevToGuard(caller, request.leaseId)
        service.transferHevToGuard(caller, request.leaseId)
        assertEquals(1, events.count { it == "guard-hold" })
        assertTrue(events.indexOf("guard-hold") < events.indexOf("process-close"))
        assertEquals(0, events.count { it == "guard-close" })
        owner.exit()
        assertEquals(1, events.count { it == "guard-close" })
    }

    @Test
    fun `failed successor retains guard and explicit stop is idempotent`() {
        val events = mutableListOf<String>()
        val owner = FakeAutoOwner()
        val service = protectedService(events, owner, failResume = true)
        val first = startRequest().copy(autoProtected = true)
        service.startHev(caller, first)
        service.transferHevToGuard(caller, first.leaseId)
        val next = startRequest().copy(autoProtected = true, guardToken = first.leaseId)
        assertThrows(IllegalStateException::class.java) { service.startHev(caller, next) }
        assertEquals(0, events.count { it == "guard-close" })
        service.stopHevGuard(caller, first.leaseId)
        service.stopHevGuard(caller, first.leaseId)
        assertEquals(1, events.count { it == "guard-close" })
    }

    @Test
    fun `failed successor after route activation reholds guard before stopping process`() {
        val events = mutableListOf<String>()
        val service = protectedService(events, FakeAutoOwner(), failSecondActivation = true)
        val first = startRequest().copy(autoProtected = true)
        service.startHev(caller, first)
        service.transferHevToGuard(caller, first.leaseId)
        val before = events.size
        val next = startRequest().copy(autoProtected = true, guardToken = first.leaseId)
        assertThrows(IllegalStateException::class.java) { service.startHev(caller, next) }
        val cleanup = events.drop(before)
        assertTrue(cleanup.indexOf("guard-hold") in 0 until cleanup.indexOf("process-close"))
        assertEquals(0, events.count { it == "guard-close" })
        service.stopHevGuard(caller, first.leaseId)
    }

    @Test
    fun `unknown successor stop and consumed old guard stop are idempotent for the owner`() {
        val events = mutableListOf<String>()
        val owner = FakeAutoOwner()
        val service = protectedService(events, owner)
        val first = startRequest().copy(autoProtected = true)
        service.startHev(caller, first)
        service.transferHevToGuard(caller, first.leaseId)
        service.stop(caller, UUID.randomUUID())
        service.stop(caller, first.leaseId)
        assertEquals(0, events.count { it == "guard-close" })
        val next = startRequest().copy(autoProtected = true, guardToken = first.leaseId)
        service.startHev(caller, next)
        service.stopHevGuard(caller, first.leaseId)
        assertEquals(0, events.count { it == "guard-close" })
        service.transferHevToGuard(caller, next.leaseId)
        service.stopHevGuard(caller, next.leaseId)
        assertEquals(1, events.count { it == "guard-close" })
    }

    @Test
    fun `unknown successor cleanup cannot release a retained guard`() {
        val events = mutableListOf<String>()
        val service = protectedService(events, FakeAutoOwner(), unknownResumeLease = true)
        val first = startRequest().copy(autoProtected = true)
        service.startHev(caller, first)
        service.transferHevToGuard(caller, first.leaseId)
        val next = startRequest().copy(autoProtected = true, guardToken = first.leaseId)
        assertThrows(IllegalStateException::class.java) { service.startHev(caller, next) }
        assertThrows(IllegalStateException::class.java) { service.stopHevGuard(caller, first.leaseId) }
        assertEquals(0, events.count { it == "guard-close" })
    }

    @Test
    fun `failed guard transfer retains HEV cleanup and can be retried`() {
        val events = mutableListOf<String>()
        val service = protectedService(events, FakeAutoOwner(), failFirstHold = true)
        val first = startRequest().copy(autoProtected = true)
        service.startHev(caller, first)
        assertThrows(IllegalStateException::class.java) { service.transferHevToGuard(caller, first.leaseId) }
        assertEquals(0, events.count { it == "process-close" })
        assertEquals(0, events.count { it == "guard-close" })
        service.transferHevToGuard(caller, first.leaseId)
        assertEquals(1, events.count { it == "process-close" })
        service.stopHevGuard(caller, first.leaseId)
        assertEquals(1, events.count { it == "guard-close" })
    }

    @Test
    fun `service shutdown releases its held guard after route cleanup`() {
        val events = mutableListOf<String>()
        val service = protectedService(events, FakeAutoOwner())
        val first = startRequest().copy(autoProtected = true)
        service.startHev(caller, first)
        service.transferHevToGuard(caller, first.leaseId)
        service.stopForServiceShutdown()
        assertTrue(events.indexOf("routes-removed") < events.indexOf("guard-close"))
        assertEquals(1, events.count { it == "guard-close" })
        assertThrows(IllegalStateException::class.java) {
            service.startHev(caller, startRequest().copy(autoProtected = true, guardToken = first.leaseId))
        }
    }

    @Test
    fun `owner death concurrent with transfer cleans the transferred guard once`() {
        val events = mutableListOf<String>()
        val owner = FakeAutoOwner()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val service = protectedService(events, owner, onHold = {
            entered.countDown()
            check(release.await(2, TimeUnit.SECONDS))
        })
        val first = startRequest().copy(autoProtected = true)
        service.startHev(caller, first)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val transfer = executor.submit { service.transferHevToGuard(caller, first.leaseId) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val death = executor.submit { owner.exit() }
            assertTrue(owner.exitStarted.await(2, TimeUnit.SECONDS))
            release.countDown()
            transfer.get(2, TimeUnit.SECONDS)
            death.get(2, TimeUnit.SECONDS)
            assertEquals(1, events.count { it == "guard-close" })
            assertTrue(events.indexOf("routes-removed") < events.indexOf("guard-close"))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `owner death concurrent with explicit guard stop does not close guard twice`() {
        val events = mutableListOf<String>()
        val owner = FakeAutoOwner()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val service = protectedService(events, owner, onGuardClose = {
            entered.countDown()
            check(release.await(2, TimeUnit.SECONDS))
        })
        val first = startRequest().copy(autoProtected = true)
        service.startHev(caller, first)
        service.transferHevToGuard(caller, first.leaseId)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val stop = executor.submit { service.stopHevGuard(caller, first.leaseId) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val death = executor.submit { owner.exit() }
            assertTrue(owner.exitStarted.await(2, TimeUnit.SECONDS))
            release.countDown()
            stop.get(2, TimeUnit.SECONDS)
            death.get(2, TimeUnit.SECONDS)
            assertEquals(1, events.count { it == "guard-close" })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private class FakeAutoOwner : WindowsAutoOwner {
        private var callback: (() -> Unit)? = null
        val exitStarted = CountDownLatch(1)
        private var exited = false
        override fun hasExited() = exited
        override fun watch(onExit: () -> Unit) {
            callback = onExit
        }
        override fun close() = Unit
        fun exit() {
            exited = true
            exitStarted.countDown()
            callback?.invoke()
        }
    }

    private fun protectedService(
        events: MutableList<String>, owner: FakeAutoOwner, failResume: Boolean = false,
        unknownResumeLease: Boolean = false, failFirstHold: Boolean = false, failSecondActivation: Boolean = false,
        onHold: () -> Unit = {}, onGuardClose: () -> Unit = {},
    ): WindowsNetworkLeaseService {
        var holdFailed = false
        var activationCount = 0
        val guard = object : ru.ozero.desktop.vpn.routing.WindowsTransferableEgressGuard {
            override fun stage(request: ru.ozero.desktop.vpn.routing.WindowsEgressGuardRequest) {
                events += "guard-stage"
            }
            override fun hold() {
                events += "guard-hold"
                onHold()
                if (failFirstHold && !holdFailed) {
                    holdFailed = true
                    error("hold failed")
                }
            }
            override fun resume(request: ru.ozero.desktop.vpn.routing.WindowsEgressGuardRequest) = Unit
            override fun close() {
                onGuardClose()
                events += "guard-close"
            }
        }
        val routes = object : ru.ozero.desktop.vpn.routing.WindowsTransferableRouteLease {
            override fun transferGuard(): ru.ozero.desktop.vpn.routing.WindowsTransferableEgressGuard {
                guard.hold()
                events += "routes-removed"
                return guard
            }
            override fun close() {
                events += "routes-close"
                guard.close()
            }
        }
        return WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "routes-active"
                    return routes
                }
            },
            resumeGuardedRoutes = { _, _ ->
                events += "guard-resume"
                if (failResume) error("resume failed")
                if (unknownResumeLease) AutoCloseable { events += "unknown-close" } else routes
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                    events += "journal-pending"
                }
                override fun markActive(leaseId: UUID) {
                    events += "journal-active"
                    activationCount++
                    if (failSecondActivation && activationCount == 2) error("journal activation failed")
                }
                override fun clear(leaseId: UUID) {
                    events += "journal-clear"
                }
            },
            hevBackend = object : WindowsHevTunnelBackend {
                override fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev) =
                    object : WindowsHevServiceProcess {
                        override fun isAlive() = true
                        override fun awaitExit(timeoutMillis: Long) = false
                        override fun exitCodeOrNull(): Int? = null
                        override fun diagnosticTail() = ""
                        override fun close() {
                            events += "process-close"
                        }
                    }
            },
            autoOwnerFactory = { owner },
        )
    }

    private fun service(
        events: MutableList<String>,
        exitCode: Int?,
        diagnostic: () -> String,
        failureRecorder: (String, Throwable) -> Unit = { _, _ -> },
        journalOverride: WindowsNetworkLeaseJournal? = null,
    ) = WindowsNetworkLeaseService(
        configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                events += "routes-active"
                return AutoCloseable { events += "routes-close" }
            }
        },
        journal = journalOverride ?: object : WindowsNetworkLeaseJournal, WindowsFailureJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "journal-pending"
            }
            override fun markActive(leaseId: UUID) {
                events += "journal-active"
            }
            override fun clear(leaseId: UUID) {
                events += "journal-clear"
            }
            override fun recordFailure(category: String, failure: Throwable) = failureRecorder(category, failure)
        },
        hevBackend = object : WindowsHevTunnelBackend {
            override fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev) =
                object : WindowsHevServiceProcess {
                    override fun isAlive() = true
                    override fun awaitExit(timeoutMillis: Long) = false
                    override fun exitCodeOrNull() = exitCode
                    override fun diagnosticTail() = diagnostic()
                    override fun close() {
                        events += "process-close"
                    }
                }.also { events += "process-start" }
        },
    )

    private fun startRequest() = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.randomUUID(),
        leaseId = UUID.randomUUID(),
        proxyHost = "127.0.0.1",
        proxyPort = 1080,
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        mtu = 1500,
        ipv4Address = "198.18.0.1",
        ipv6Address = "fc00::1",
        udpMode = true,
        wintunRingCapacityBytes = 4_194_304,
        startupGraceMillis = 250,
        routePlan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("198.51.100.8/32"),
        ),
    )
}
