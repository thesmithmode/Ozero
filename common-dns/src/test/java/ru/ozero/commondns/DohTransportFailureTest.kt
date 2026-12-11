package ru.ozero.commondns

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class DohTransportFailureTest {
    @Test
    fun adapterRejectsInvalidNamesBeforeSubmittingCalls() = runTest {
        val client = mockk<OkHttpClient>()
        val adapter = DohResolver(client = client).asDnsResolver()

        assertEquals(DohResult.Failure("invalid hostname"), adapter.resolve("..."))
        verify(exactly = 0) { client.newCall(any()) }
    }

    @Test
    fun missingIoMessageUsesFallbackReason() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { throw IOException() }.build()
        val adapter = DohResolver(client = client).asDnsResolver()

        assertEquals(DohResult.Failure("network error"), adapter.resolve("example.org"))
    }

    @Test
    fun successfulResponseWithoutBodyIsClosedAndReportedAsFailure() = runTest {
        val response = mockk<Response>(relaxUnitFun = true)
        every { response.isSuccessful } returns true
        every { response.body } returns null
        val call = mockk<Call>()
        every { call.execute() } returns response
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } returns call

        val result = DohResolver(client = client).resolveAAAA("example.org")

        assertEquals(DohResult.Failure("empty body"), result)
        verify(exactly = 1) { response.close() }
    }
}
