package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk

abstract class NativeHevTunnelGatewayFixture {
    protected val loader: TProxyLoader = object : TProxyLoader {
        override fun loadOnce() = Unit
        override val libraryLoaded: Boolean = true
        override val loadError: String? = null
    }

    protected fun pfd(fd: Int): ParcelFileDescriptor {
        val duplicate = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { this@mockk.fd } returns fd + 1000
        }
        return mockk(relaxed = true) {
            every { this@mockk.fd } returns fd
            every { this@mockk.dup() } returns duplicate
        }
    }

    protected fun waitUntil(predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(10L)
        }
        return predicate()
    }
}
