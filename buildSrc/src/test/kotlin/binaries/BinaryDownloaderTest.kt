package binaries

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

class BinaryDownloaderTest {
    private lateinit var server: MockWebServer

    @TempDir
    lateinit var tmp: Path

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun bodyResponse(bytes: ByteArray): MockResponse {
        val buffer = Buffer().write(bytes)
        return MockResponse().setResponseCode(200).setBody(buffer)
    }

    @Test
    fun `authenticated fallback preserves SHA verification and cache behavior`() {
        val data = "private-binary".toByteArray()
        server.enqueue(MockResponse().setResponseCode(404))
        val fallback: (String, Path) -> Boolean = { _, target ->
            Files.write(target, data)
            true
        }
        val downloader = BinaryDownloader(
            cacheDir = tmp.resolve("private-cache"),
            retryDelaysMs = emptyList(),
            githubDownloader = fallback,
        )
        val target = tmp.resolve("private/asset.so")

        downloader.download(server.url("/missing.so").toString(), sha256(data), target)

        assertThat(Files.readAllBytes(target)).isEqualTo(data)
        downloader.download(server.url("/missing.so").toString(), sha256(data), tmp.resolve("copy/asset.so"))
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `authenticated fallback cannot bypass SHA integrity verification`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val downloader = BinaryDownloader(
            cacheDir = tmp.resolve("private-cache"),
            retryDelaysMs = emptyList(),
            githubDownloader = { _, target ->
                Files.writeString(target, "wrong-binary")
                true
            },
        )
        val target = tmp.resolve("private/asset.so")

        assertThatThrownBy {
            downloader.download(server.url("/missing.so").toString(), "0".repeat(64), target)
        }.isInstanceOf(IntegrityException::class.java)
        assertThat(Files.exists(target)).isFalse()
    }

    @Test
    fun `downloads file and writes to destination with matching SHA`() {
        val data = "byedpi-binary".toByteArray()
        server.enqueue(bodyResponse(data))
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))
        downloader.download(server.url("/x.so").toString(), sha256(data), dst)
        assertThat(Files.readAllBytes(dst)).isEqualTo(data)
    }

    @Test
    fun `accepts final successful HTTP status code`() {
        val data = "edge-success-binary".toByteArray()
        server.enqueue(bodyResponse(data).setResponseCode(299))
        val dst = tmp.resolve("out/edge.so")
        val downloader = BinaryDownloader(cacheDir = tmp.resolve("cache"), retryDelaysMs = emptyList())

        downloader.download(server.url("/edge.so").toString(), sha256(data), dst)

        assertThat(Files.readAllBytes(dst)).isEqualTo(data)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `cache hit short-circuits — no HTTP call on second download`() {
        val data = "byedpi-binary".toByteArray()
        val sha = sha256(data)
        server.enqueue(bodyResponse(data))
        val cache = tmp.resolve("cache")
        val dst1 = tmp.resolve("a/libbyedpi.so")
        val dst2 = tmp.resolve("b/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))
        downloader.download(server.url("/x.so").toString(), sha, dst1)
        downloader.download(server.url("/x.so").toString(), sha, dst2)
        assertThat(Files.readAllBytes(dst2)).isEqualTo(data)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `poisoned cache hit is discarded and refetched before copy`() {
        val data = "byedpi-binary".toByteArray()
        val poisoned = "poisoned-binary".toByteArray()
        val sha = sha256(data)
        server.enqueue(bodyResponse(data))
        val cache = tmp.resolve("cache")
        val cached = cache.resolve(sha).resolve("libbyedpi.so")
        val dst = tmp.resolve("out/libbyedpi.so")
        Files.createDirectories(cached.parent)
        Files.write(cached, poisoned)
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))

        downloader.download(server.url("/x.so").toString(), sha, dst)

        assertThat(Files.readAllBytes(dst)).isEqualTo(data)
        assertThat(Files.readAllBytes(cached)).isEqualTo(data)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `503 503 200 — retries succeed`() {
        val data = "byedpi-binary".toByteArray()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(bodyResponse(data))
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))
        downloader.download(server.url("/x.so").toString(), sha256(data), dst)
        assertThat(Files.readAllBytes(dst)).isEqualTo(data)
        assertThat(server.requestCount).isEqualTo(3)
    }

    @Test
    fun `three retry delays allow success on fourth attempt`() {
        val data = "masterdns-binary".toByteArray()
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }
        server.enqueue(bodyResponse(data))
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libmdnsvpn.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))

        downloader.download(server.url("/x.so").toString(), sha256(data), dst)

        assertThat(Files.readAllBytes(dst)).isEqualTo(data)
        assertThat(server.requestCount).isEqualTo(4)
    }

    @Test
    fun `404 fails immediately with canonical message — no retry`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))
        assertThatThrownBy {
            downloader.download(server.url("/x.so").toString(), "0".repeat(64), dst)
        }
            .isInstanceOf(BinaryDownloadException::class.java)
            .hasMessageContaining("404")
            .hasMessageContaining("gh workflow run binaries.yml")
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `unexpected non retryable status fails immediately`() {
        server.enqueue(MockResponse().setResponseCode(403))
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))
        assertThatThrownBy {
            downloader.download(server.url("/x.so").toString(), "0".repeat(64), dst)
        }
            .isInstanceOf(BinaryDownloadException::class.java)
            .hasMessageContaining("Unexpected HTTP 403")
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `5xx persistent fails after exhausting retries`() {
        repeat(4) { server.enqueue(MockResponse().setResponseCode(500)) }
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))
        assertThatThrownBy {
            downloader.download(server.url("/x.so").toString(), "0".repeat(64), dst)
        }
            .isInstanceOf(BinaryDownloadException::class.java)
            .hasMessageContaining("500")
        assertThat(server.requestCount).isEqualTo(4)
    }

    @Test
    fun `599 is treated as retryable server error`() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(599)) }
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0))

        assertThatThrownBy {
            downloader.download(server.url("/x.so").toString(), "0".repeat(64), dst)
        }
            .isInstanceOf(BinaryDownloadException::class.java)
            .hasMessageContaining("599")

        assertThat(server.requestCount).isEqualTo(3)
    }

    @Test
    fun `GitHub 618 asset response is retried and verified`() {
        val data = "pinned-release-binary".toByteArray()
        server.enqueue(MockResponse().setResponseCode(618))
        server.enqueue(bodyResponse(data))
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libmdnsvpn.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0))

        downloader.download(server.url("/x.so").toString(), sha256(data), dst)

        assertThat(Files.readAllBytes(dst)).isEqualTo(data)
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `single retry delay allows one retry before final failure`() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(500)) }
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0))

        assertThatThrownBy {
            downloader.download(server.url("/x.so").toString(), "0".repeat(64), dst)
        }
            .isInstanceOf(BinaryDownloadException::class.java)
            .hasMessageContaining("after 2 attempts")
            .hasMessageContaining("HTTP 500")

        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `SHA mismatch fails without retry`() {
        val data = "byedpi-binary".toByteArray()
        server.enqueue(bodyResponse(data))
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))
        assertThatThrownBy {
            downloader.download(server.url("/x.so").toString(), "0".repeat(64), dst)
        }
            .isInstanceOf(IntegrityException::class.java)
        assertThat(Files.exists(dst)).isFalse()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `io failures are retried and wrapped after exhaustion`() {
        val url = server.url("/x.so").toString()
        server.shutdown()
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0, 0, 0))

        assertThatThrownBy {
            downloader.download(url, "0".repeat(64), dst)
        }
            .isInstanceOf(BinaryDownloadException::class.java)
            .hasMessageContaining("after 4 attempts")
            .hasCauseInstanceOf(java.io.IOException::class.java)
    }

    @Test
    fun `empty retry schedule performs one initial request without retry`() {
        server.enqueue(MockResponse().setResponseCode(500))
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = emptyList())

        assertThatThrownBy {
            downloader.download(server.url("/x.so").toString(), "0".repeat(64), dst)
        }
            .isInstanceOf(BinaryDownloadException::class.java)
            .hasMessageContaining("after 1 attempts")

        assertThat(server.requestCount).isEqualTo(1)
        assertThat(Files.exists(dst)).isFalse()
    }

    @Test
    fun `io failure on final attempt reports wrapped message without retry sleep`() {
        val url = server.url("/x.so").toString()
        server.shutdown()
        val cache = tmp.resolve("cache")
        val dst = tmp.resolve("out/libbyedpi.so")
        val downloader = BinaryDownloader(cacheDir = cache, retryDelaysMs = listOf(0))

        assertThatThrownBy {
            downloader.download(url, "0".repeat(64), dst)
        }
            .isInstanceOf(BinaryDownloadException::class.java)
            .hasMessageContaining("after 2 attempts")
            .hasCauseInstanceOf(java.io.IOException::class.java)
    }
}
