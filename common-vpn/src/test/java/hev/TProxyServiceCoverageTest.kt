package hev

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TProxyServiceCoverageTest {

    @AfterEach
    fun reset() {
        TProxyService.resetForTest()
    }

    @Test
    fun loadOnceRecordsNativeLoadFailureAndDoesNotThrow() {
        TProxyService.resetForTest()

        TProxyService.loadOnce()

        assertFalse(TProxyService.libraryLoaded)
        assertNotNull(TProxyService.loadError)
    }

    @Test
    fun loadOnceIsIdempotentAfterFirstAttempt() {
        TProxyService.resetForTest()

        TProxyService.loadOnce()
        val firstError = TProxyService.loadError
        TProxyService.loadOnce()

        assertFalse(TProxyService.libraryLoaded)
        assertTrue(firstError === TProxyService.loadError || firstError == TProxyService.loadError)
    }

    @Test
    fun loadOnceRecordsSuccessfulNativeLoad() {
        TProxyService.resetForTest()
        val loader: (String) -> Unit = { library -> assertTrue(library == "hev-ozero-socks5-tunnel") }
        setField("libraryLoader", loader)

        TProxyService.loadOnce()

        assertTrue(TProxyService.libraryLoaded)
        assertTrue(TProxyService.loadError == null)
    }

    @Test
    fun loadOnceRecordsSecurityFailure() {
        TProxyService.resetForTest()
        val loader: (String) -> Unit = { throw SecurityException("blocked") }
        setField("libraryLoader", loader)

        TProxyService.loadOnce()

        assertFalse(TProxyService.libraryLoaded)
        assertTrue(TProxyService.loadError == "blocked")
    }

    @Test
    fun loadOnceRecordsUnexpectedFailureWithoutMessage() {
        TProxyService.resetForTest()
        val loader: (String) -> Unit = { throw IllegalStateException() }
        setField("libraryLoader", loader)

        TProxyService.loadOnce()

        assertFalse(TProxyService.libraryLoaded)
        assertTrue(TProxyService.loadError == "IllegalStateException: no message")
    }

    @Test
    fun loadOnceUsesExceptionTypeWhenNativeLinkErrorHasNoMessage() {
        TProxyService.resetForTest()
        val loader: (String) -> Unit = { throw UnsatisfiedLinkError() }
        setField("libraryLoader", loader)

        TProxyService.loadOnce()

        assertFalse(TProxyService.libraryLoaded)
        assertTrue(TProxyService.loadError == "UnsatisfiedLinkError")
    }

    private fun TProxyService.resetForTest() {
        setField("libraryLoaded", false)
        setField("loadError", null)
        setField("loadAttempted", false)
        setField("libraryLoader", { library: String -> System.loadLibrary(library) })
    }

    private fun setField(name: String, value: Any?) {
        val field = TProxyService::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(TProxyService, value)
    }
}
