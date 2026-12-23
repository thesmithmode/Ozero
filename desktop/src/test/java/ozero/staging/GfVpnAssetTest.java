package ozero.staging;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;

class GfVpnAssetTest {
    @TempDir Path dir;
    private static final byte[] GOOD = {'a', 'b', 'c'};
    private static final String PIN = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private record Reply(int status, long length, InputStream body) {}
    private static Reply reply(int code) { return new Reply(code, GOOD.length, new ByteArrayInputStream(GOOD)); }
    private Path target() { return dir.resolve("asset"); }

    /** No resolver, network, Gradle services or external assets. A fresh connection is required on each attempt. */
    private static class Script extends URLStreamHandler {
        final Queue<Reply> responses;
        int opened, disconnected;
        Script(Reply... replies) { responses = new ArrayDeque<>(Arrays.asList(replies)); }
        URL url() throws IOException { return new URL(null, "https://fixture.invalid/pinned", this); }
        @Override protected URLConnection openConnection(URL u) {
            Reply reply = responses.remove();
            opened++;
            return new HttpURLConnection(u) {
                @Override public int getResponseCode() {
                    assertTrue(getConnectTimeout() > 0 && getConnectTimeout() <= 10_000);
                    assertTrue(getReadTimeout() > 0 && getReadTimeout() <= 30_000);
                    assertFalse(getUseCaches());
                    return reply.status();
                }
                @Override public long getContentLengthLong() { return reply.length(); }
                @Override public InputStream getInputStream() { return reply.body(); }
                @Override public void disconnect() { disconnected++; }
                @Override public boolean usingProxy() { return false; }
                @Override public void connect() {}
            };
        }
    }

    private void stage(Script script) throws Exception {
        GfVpnAsset.stage(script.url(), PIN, target(), 64, 5_000, 0);
    }

    private void assertClean(Script script, int expectedCalls) throws IOException {
        assertEquals(expectedCalls, script.opened);
        assertEquals(expectedCalls, script.disconnected);
        try (var paths = Files.list(dir)) {
            assertTrue(paths.noneMatch(p -> p.toString().endsWith(".part")));
        }
    }

    @Test void gatewayErrorsRetryAndRepairedCacheIsReusedOffline() throws Exception {
        for (int status : new int[]{502, 503, 504}) {
            Files.write(target(), new byte[]{42});
            Script script = new Script(reply(status), reply(200));
            stage(script);
            assertArrayEquals(GOOD, Files.readAllBytes(target()));
            stage(script); // valid cache: must not open a third connection
            assertClean(script, 2);
        }
    }

    @Test void readTimeoutDiscardsPartialBytesBeforeNextAttempt() throws Exception {
        InputStream interruptedBody = new InputStream() {
            int calls;
            @Override public int read() throws IOException { throw new AssertionError("Use buffered reads"); }
            @Override public int read(byte[] b, int offset, int length) throws IOException {
                if (calls++ > 0) throw new SocketTimeoutException("fixture read timeout");
                b[offset] = 42;
                return 1;
            }
        };
        Script script = new Script(new Reply(200, -1, interruptedBody), reply(200));
        stage(script);
        assertArrayEquals(GOOD, Files.readAllBytes(target()));
        assertClean(script, 2);
    }

    @Test void retriesAreCappedAndBudgetDoesNotRestartBetweenAttempts() throws Exception {
        Script unavailable = new Script(reply(504), reply(502), reply(503));
        assertThrows(IOException.class, () -> stage(unavailable));
        assertClean(unavailable, 3);
        Script noTimeForRetry = new Script(reply(504));
        assertThrows(IOException.class, () -> GfVpnAsset.stage(noTimeForRetry.url(), PIN, target(), 64, 500, 1000));
        assertClean(noTimeForRetry, 1);
        assertFalse(Files.exists(target()));
    }

    @Test void permanentFailuresNeverPublishOrRetry() throws Exception {
        for (Reply reply : Arrays.asList(
                reply(404), reply(206), new Reply(200, 65, null), new Reply(200, 0, null),
                new Reply(200, 4, new ByteArrayInputStream(GOOD)),
                new Reply(200, -1, new ByteArrayInputStream(new byte[65])),
                new Reply(200, -1, new ByteArrayInputStream(new byte[0])),
                new Reply(200, -1, new ByteArrayInputStream(new byte[]{42})))) {
            Script script = new Script(reply);
            assertThrows(IOException.class, () -> stage(script));
            assertFalse(Files.exists(target()));
            assertClean(script, 1);
        }
    }
}
