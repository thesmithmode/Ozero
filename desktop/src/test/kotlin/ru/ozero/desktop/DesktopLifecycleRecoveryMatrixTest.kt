package ru.ozero.desktop

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection

internal class DesktopLifecycleRecoveryMatrixTest : MainDesktopActionFixture() {
    @Test
    fun `registration publication cancels before execution when either owner is cancelled`() = runBlocking {
        for ((cancelled, attemptCancelled) in listOf(false to false, true to false, false to true)) {
            var ran = false
            val published = AtomicReference<Job?>(null)
            val registration = launch(start = CoroutineStart.LAZY) { ran = true }
            publishWarpRegistration(registration, AtomicBoolean(cancelled), published) { attemptCancelled }
            registration.join()
            assertTrue(published.get() === registration)
            assertEquals(cancelled || attemptCancelled, registration.isCancelled)
            assertEquals(!cancelled && !attemptCancelled, ran)
        }
    }

    @Test
    fun `rejected and cancelled preparations close every unowned target`() {
        for (cancelled in listOf(false, true)) {
            val cancellation = DesktopEngineSwitch.Cancellation("WARP")
            if (cancelled) cancellation.cancel()
            val closed = mutableListOf<Int>()
            val targets = listOf(
                AutoCloseable { closed.add(1) },
                AutoCloseable {
                    closed.add(2)
                    throw IOException("close failed")
                },
                AutoCloseable { closed.add(3) },
            )
            var starts = 0
            val outcome = startPreparedDesktopTargets(cancellation, targets) {
                starts++
                CompletableFuture.completedFuture(DesktopProxyConnection.StartOutcome.Rejected)
            }.get(5, TimeUnit.SECONDS)
            assertEquals(if (cancelled) 0 else 1, starts)
            assertEquals(setOf(1, 2, 3), closed.toSet())
            assertEquals(3, closed.size)
            assertTrue(outcome is DesktopEngineStartOutcome.Failed)
            assertFalse((outcome as DesktopEngineStartOutcome.Failed).cleanupComplete)
        }
    }

    @Test
    fun `successful preparation transfers all targets without closing them`() {
        var closed = 0
        val targets = List(3) { AutoCloseable { closed++ } }
        val outcome = startPreparedDesktopTargets(null, targets, cleanupComplete = { error("Still owned") }) {
            CompletableFuture.completedFuture(DesktopProxyConnection.StartOutcome.Started)
        }.get(5, TimeUnit.SECONDS)
        assertEquals(DesktopEngineStartOutcome.Started, outcome)
        assertEquals(0, closed)
    }

    @Test
    fun `chain resolution rejects removed or malformed wrappers even without chain preference`() {
        val group = cachedSource("Chain")
        val (primary, wrapper) = group.profiles.mapIndexed { index, server ->
            server.copy(
                profileJson = """
                    {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                     "outbounds":[{"type":"socks","tag":"proxy","server":"node$index.example","server_port":443},
                                  {"type":"direct","tag":"direct"}],
                     "route":{"final":"proxy"}}
                """.trimIndent(),
            )
        }
        with(desktop) {
            subscriptionGroups = listOf(group.copy(profiles = listOf(primary, wrapper)))
            profile = SingboxDesktopProfile.parse(primary.profileJson)
            userPreferences = userPreferences.copy(
                lastEngineId = SINGBOX_ENGINE_ID,
                selectedServerId = "sb-${primary.id}",
                singboxSelectionId = "sb-${primary.id}",
                singboxChainProfileIds = listOf(wrapper.id),
            )
            assertTrue(resolveConfiguredSingbox(requireChainConfig = false).isSuccess)

            subscriptionGroups = listOf(group.copy(profiles = listOf(primary)))
            assertEquals(
                "Обновите подписку: один из узлов цепочки больше недоступен.",
                resolveConfiguredSingbox(requireChainConfig = false).exceptionOrNull()?.message,
            )
            subscriptionGroups = listOf(group.copy(profiles = listOf(primary, wrapper.copy(profileJson = "{"))))
            assertEquals(
                "Не удалось собрать цепочку sing-box из выбранных профилей.",
                resolveConfiguredSingbox(requireChainConfig = false).exceptionOrNull()?.message,
            )
            assertEquals(listOf(wrapper.id), userPreferences.singboxChainProfileIds)
        }
    }

    @Test
    fun `export cancellation and reentrant busy state preserve destination and erase supplied password`() {
        val destination = home.resolve("existing.backup").toFile()
        Files.writeString(destination.toPath(), "existing")
        with(desktop) {
            var supplied: CharArray? = null
            var request = 0
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    assertTrue(save)
                    return destination
                }

                override fun requestPassword(confirm: Boolean): CharArray? {
                    assertTrue(confirm)
                    request++
                    if (request == 1) return null
                    desktopBackupBusy = true
                    return "secret".toCharArray().also { supplied = it }
                }
            }
            exportDesktopBackup(setOf(BackupCategory.MASQUE))
            assertFalse(desktopBackupBusy)
            exportDesktopBackup(setOf(BackupCategory.MASQUE))
            assertTrue(desktopBackupBusy)
            assertTrue(checkNotNull(supplied).all { it == '\u0000' })
            assertEquals("existing", Files.readString(destination.toPath()))
            desktopBackupBusy = false
        }
    }

    @Test
    fun `transport changes preserve stored settings on failure and recover after file repair`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            saveMasqueTransport(MasqueTransport.H2)
            assertEquals(MasqueTransport.H2, masqueProfileStore.load().transport)
            val previous = masqueSettings
            val file = DesktopPaths.current.masqueProfile()
            Files.writeString(file, "{broken")
            saveMasqueTransport(MasqueTransport.H3)
            assertEquals("Не удалось сохранить транспорт MASQUE.", masqueError)
            assertEquals(previous, masqueSettings)
            assertEquals("{broken", Files.readString(file))

            masqueProfileStore.save(previous)
            desktopBackupRestoring = true
            saveMasqueTransport(MasqueTransport.H3)
            assertEquals(previous, masqueProfileStore.load())
            desktopBackupRestoring = false
            saveMasqueTransport(MasqueTransport.H3)
            assertEquals(MasqueTransport.H3, masqueProfileStore.load().transport)
            assertNull(masqueError)
        }
    }
}
