package ru.ozero.enginefptn

import android.util.Base64
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal const val DETACHED_READ_WRITE_FD = 42

abstract class FptnEngineTestFixture {
    protected lateinit var store: InMemoryFptnConfigStore
    protected lateinit var engine: FptnEngine

    @BeforeEach
    fun setUp() {
        store = InMemoryFptnConfigStore()
        engine = FptnEngine(store)
        mockkStatic(Base64::class)
        every { Base64.decode(any<String>(), any<Int>()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>().trim())
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Base64::class)
    }

    protected fun validTokenB64(host: String = "1.2.3.4", countryCode: String = "", port: Int = 443): String {
        val json = """{"version":1,"username":"u","password":"p",
            "servers":[{"name":"S1","host":"$host","port":$port,"countryCode":"$countryCode"}]}"""
        return java.util.Base64.getEncoder().encodeToString(json.toByteArray())
    }

    protected fun tokenFromJson(json: String): String =
        java.util.Base64.getEncoder().encodeToString(json.toByteArray())

    protected fun multiServerTokenB64(): String {
        val json = """{"version":1,"username":"u","password":"p",
            "servers":[
              {"name":"S1","host":"203.0.113.1","port":443},
              {"name":"S2","host":"127.0.0.1","port":443}
            ]}"""
        return java.util.Base64.getEncoder().encodeToString(json.toByteArray())
    }

    protected fun manyServerTokenB64(count: Int): String {
        val servers = (1..count).joinToString(",") { index ->
            """{"name":"S$index","host":"203.0.113.$index","port":443}"""
        }
        return tokenFromJson("""{"version":1,"username":"u","password":"p","servers":[$servers]}""")
    }

    protected fun tokenData(vararg servers: FptnServer): FptnTokenData =
        FptnTokenData(
            version = 1,
            username = "u",
            password = "p",
            servers = servers.toList(),
        )

    protected fun server(name: String): FptnServer =
        FptnServer(
            name = name,
            host = "$name.example.com",
            port = 443,
            md5Fingerprint = "",
            countryCode = "",
        )

    protected fun fakeTunIo(
        inputBytes: ByteArray = ByteArray(0),
        input: InputStream = ByteArrayInputStream(inputBytes),
        output: OutputStream = ByteArrayOutputStream(),
        onAttachComplete: () -> Unit = {},
        onAttachAbort: () -> Unit = {},
    ): FptnTunIo =
        object : FptnTunIo {
            override fun open(tunFd: Int): FptnTunStreams =
                FptnTunStreams(
                    pfd = null,
                    input = input,
                    output = output,
                    onAttachComplete = onAttachComplete,
                    onAttachAbort = onAttachAbort,
                )
        }

    protected fun failingInputStream(): InputStream =
        object : InputStream() {
            override fun read(): Int {
                throw IOException("read failed")
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                throw IOException("read failed")
            }
        }

    protected fun failingOutputStream(): OutputStream =
        object : OutputStream() {
            override fun write(value: Int) {
                throw IOException("write failed")
            }

            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                throw IOException("write failed")
            }
        }

    protected fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            Thread.sleep(10)
        }
        return predicate()
    }

    protected fun Any.getPrivate(name: String): Any? = javaClass.getDeclaredField(name).apply {
        isAccessible = true
    }.get(this)

    protected fun Any.setPrivate(name: String, value: Any?) {
        val field = javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(this, value)
    }

    protected class FakeWebSocketClient(
        override val libraryLoaded: Boolean = true,
        override val loadError: String? = null,
        private val createFailure: RuntimeException? = null,
        private val runFailure: RuntimeException? = null,
        private val createdHandle: Long = 11L,
        private val runResult: Boolean = true,
    ) : FptnWebSocketClient {
        override var onOpen: () -> Unit = {}
        override var onMessage: (ByteArray) -> Unit = {}
        override var onFailure: () -> Unit = {}
        override var onSocketOpened: (Int) -> Unit = {}
        var loadCalls = 0
        var destroyFailure: RuntimeException? = null
        var stopFailure: RuntimeException? = null
        val createdServerIps = mutableListOf<String>()
        val createdAccessTokens = mutableListOf<String>()
        val runHandles = mutableListOf<Long>()
        val destroyedHandles = mutableListOf<Long>()
        val stoppedHandles = mutableListOf<Long>()
        val sentPayloads = mutableListOf<ByteArray>()
        val sentLengths = mutableListOf<Long>()

        override fun loadOnce() {
            loadCalls++
        }

        override fun nativeCreate(
            serverIp: String,
            serverPort: Int,
            tunIpv4: String,
            tunIpv6: String,
            sni: String,
            accessToken: String,
            md5Fingerprint: String,
            censorshipStrategy: String,
        ): Long {
            createFailure?.let { throw it }
            createdServerIps += serverIp
            createdAccessTokens += accessToken
            return createdHandle
        }

        override fun nativeDestroy(handle: Long) {
            destroyedHandles += handle
            destroyFailure?.let { throw it }
        }

        override fun nativeRun(handle: Long): Boolean {
            runFailure?.let { throw it }
            runHandles += handle
            return runResult
        }

        override fun nativeStop(handle: Long): Boolean {
            stoppedHandles += handle
            stopFailure?.let { throw it }
            return true
        }

        override fun nativeSend(handle: Long, data: ByteArray, length: Long): Boolean {
            sentPayloads += data.copyOf(length.toInt())
            sentLengths += length
            return true
        }
        override fun nativeIsStarted(handle: Long): Boolean = true
    }

    protected class FakeHttpsClient(
        private val postResponses: ArrayDeque<FptnNativeResponse> = ArrayDeque(),
        private val postFailures: ArrayDeque<RuntimeException> = ArrayDeque(),
        private val createFailure: RuntimeException? = null,
    ) : FptnHttpsClient {
        val createdHosts = mutableListOf<String>()
        val destroyedHandles = mutableListOf<Long>()
        private var nextHandle = 1L

        override fun nativeCreate(
            host: String,
            port: Int,
            sni: String,
            md5Fingerprint: String,
            censorshipStrategy: String,
        ): Long {
            return synchronized(this) {
                createFailure?.let { throw it }
                createdHosts += host
                nextHandle++
            }
        }

        override fun nativeDestroy(handle: Long) {
            synchronized(this) {
                destroyedHandles += handle
            }
        }

        override fun nativeGet(handle: Long, path: String, timeoutSeconds: Int): FptnNativeResponse =
            error("GET is not used by FptnEngine auth")

        override fun nativePost(
            handle: Long,
            path: String,
            body: String,
            timeoutSeconds: Int,
        ): FptnNativeResponse {
            return synchronized(this) {
                if (postFailures.isNotEmpty()) throw postFailures.removeFirst()
                if (postResponses.size > 1) postResponses.removeFirst() else postResponses.first()
            }
        }
    }
}
