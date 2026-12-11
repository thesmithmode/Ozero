package ru.ozero.enginegfvpn;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class GfVpnSocksTlsTest {
    @TempDir Path temp;

    @Test void authenticatedTunnelAcceptsOnlyAnHttpsNoContentResponse() throws Exception {
        SSLContext original = SSLContext.getDefault();
        SSLContext local = localhostTls();
        try {
            SSLContext.setDefault(local);
            assertTrue(probe(local, "HTTP/1.1 204 No Content\r\n") >= 0);
            assertTrue(probe(local, "HTTP/1.0 204\n") >= 0);
            for (String line : new String[]{"HTTP/1.1 200 OK\r\n", "x".repeat(300) + "\n"}) {
                IOException failure = assertThrows(IOException.class, () -> probe(local, line));
                assertEquals("Routed probe did not return 204", failure.getMessage());
            }
        } finally {
            SSLContext.setDefault(original);
        }
    }

    private SSLContext localhostTls() throws Exception {
        Path store = temp.resolve("test.p12");
        String password = UUID.randomUUID().toString();
        Process process = new ProcessBuilder(
            java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "test", "-keystore", store.toString(),
            "-storetype", "PKCS12", "-storepass", password, "-keyalg", "EC",
            "-dname", "CN=localhost", "-ext", "SAN=dns:www.gstatic.com", "-validity", "1"
        ).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            process.destroyForcibly();
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, password.toCharArray());
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, password.toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        SSLContext local = SSLContext.getInstance("TLS");
        local.init(managers.getKeyManagers(), trust.getTrustManagers(), null);
        return local;
    }

    private long probe(SSLContext tls, String response) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            Future<Void> exchange = worker.submit(() -> {
                try (Socket peer = server.accept()) {
                    peer.setSoTimeout(5000);
                    DataInputStream input = new DataInputStream(peer.getInputStream());
                    OutputStream output = peer.getOutputStream();
                    assertArrayEquals(new byte[]{5, 1, 2}, readBytes(input, 3));
                    output.write(new byte[]{5, 2});
                    assertEquals(1, input.readUnsignedByte());
                    assertEquals("user", readString(input));
                    assertEquals("pass", readString(input));
                    output.write(new byte[]{1, 0});
                    assertArrayEquals(new byte[]{5, 1, 0, 3}, readBytes(input, 4));
                    assertEquals("www.gstatic.com", readString(input));
                    assertEquals(443, input.readUnsignedShort());
                    output.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 1});
                    try (SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket(peer, "localhost", 443, true)) {
                        socket.setUseClientMode(false);
                        socket.setSoTimeout(5000);
                        BufferedReader lines = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        assertEquals("GET /generate_204 HTTP/1.1", lines.readLine());
                        assertEquals("Host: www.gstatic.com", lines.readLine());
                        assertEquals("Connection: close", lines.readLine());
                        assertEquals("", lines.readLine());
                        socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                    }
                }
                return null;
            });
            try {
                return GfVpnSocksProbe.probe(server.getLocalPort(), "user", "pass");
            } finally {
                exchange.get(6, TimeUnit.SECONDS);
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private byte[] readBytes(DataInputStream input, int length) throws IOException {
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return bytes;
    }

    private String readString(DataInputStream input) throws IOException {
        return new String(readBytes(input, input.readUnsignedByte()), StandardCharsets.US_ASCII);
    }
}
