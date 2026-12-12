package ru.ozero.enginegfvpn;

import static org.junit.jupiter.api.Assertions.*;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Exercises SOCKS5 protocol rejection and reply-address variants without a real proxy. */
class GfVpnSocksProbeProtocolMatrixTest {
    @Test void rejectsInvalidCredentialsHostAndPortBeforeWriting() throws Exception {
        try (Socket socket = new Socket()) {
            assertThrows(IOException.class, () -> GfVpnSocksProbe.connect(socket, "", "p", "host", 443));
            assertThrows(IOException.class, () -> GfVpnSocksProbe.connect(socket, "u", "", "host", 443));
            assertThrows(IOException.class, () -> GfVpnSocksProbe.connect(socket, "u".repeat(256), "p", "host", 443));
            assertThrows(IOException.class, () -> GfVpnSocksProbe.connect(socket, "u", "p".repeat(256), "host", 443));
            assertThrows(IOException.class, () -> GfVpnSocksProbe.connect(socket, "u", "p", "", 443));
            assertThrows(IOException.class, () -> GfVpnSocksProbe.connect(socket, "u", "p", "h".repeat(256), 443));
            assertThrows(IOException.class, () -> GfVpnSocksProbe.connect(socket, "u", "p", "host", 0));
            assertThrows(IOException.class, () -> GfVpnSocksProbe.connect(socket, "u", "p", "host", 65536));
        }
    }

    @Test void rejectsUnexpectedGreetingAndAuthenticationResponses() throws Exception {
        assertProtocolFailure(new byte[]{4, 2}, new byte[]{1, 0}, new byte[]{5, 0, 0});
        assertProtocolFailure(new byte[]{5, 0}, new byte[]{1, 0}, new byte[]{5, 0, 0});
        assertProtocolFailure(new byte[]{5, 2}, new byte[]{1, 1}, new byte[]{5, 0, 0});
        assertProtocolFailure(new byte[]{5, 2}, new byte[]{2, 0}, new byte[]{5, 0, 0});
    }

    @Test void rejectsConnectErrorAndUnknownReplyAddressType() throws Exception {
        assertProtocolFailure(new byte[]{5, 2}, new byte[]{1, 0}, new byte[]{5, 5, 0, 1});
        assertProtocolFailure(new byte[]{5, 2}, new byte[]{1, 0}, new byte[]{4, 0, 0, 1});
        assertProtocolFailure(new byte[]{5, 2}, new byte[]{1, 0}, new byte[]{5, 0, 1, 1});
        assertProtocolFailure(new byte[]{5, 2}, new byte[]{1, 0}, new byte[]{5, 0, 0, 2});
    }

    @Test void consumesIpv4Ipv6AndDomainReplyAddresses() throws Exception {
        for (byte[] reply : new byte[][]{
            {5, 0, 0, 1, 127, 0, 0, 1},
            {5, 0, 0, 4},
            {5, 0, 0, 3, 4, 't', 'e', 's', 't'},
        }) {
            assertProtocolSuccess(reply);
        }
    }

    private static void assertProtocolFailure(byte[] greeting, byte[] auth, byte[] reply) throws Exception {
        assertThrows(IOException.class, () -> exchange(greeting, auth, reply));
    }

    private static void assertProtocolSuccess(byte[] reply) throws Exception {
        exchange(new byte[]{5, 2}, new byte[]{1, 0}, reply);
    }

    private static void exchange(byte[] greeting, byte[] auth, byte[] reply) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> peer = worker.submit(() -> {
                try (Socket accepted = server.accept()) {
                    accepted.setSoTimeout(2_000);
                    DataInputStream input = new DataInputStream(accepted.getInputStream());
                    byte[] hello = new byte[3];
                    input.readFully(hello);
                    accepted.getOutputStream().write(greeting);
                    if (!matches(greeting, new byte[]{5, 2})) return;

                    assertEquals(1, input.readUnsignedByte());
                    byte[] username = new byte[input.readUnsignedByte()];
                    input.readFully(username);
                    int passwordLength = input.readUnsignedByte();
                    skipFully(input, passwordLength);
                    accepted.getOutputStream().write(auth);
                    if (!matches(auth, new byte[]{1, 0})) return;

                    byte[] connectHeader = new byte[4];
                    input.readFully(connectHeader);
                    assertArrayEquals(new byte[]{5, 1, 0, 3}, connectHeader);
                    int hostLength = input.readUnsignedByte();
                    skipFully(input, hostLength + 2);
                    accepted.getOutputStream().write(reply);
                    if (reply.length >= 4 && reply[3] == 1) accepted.getOutputStream().write(new byte[2]);
                    else if (reply.length >= 4 && reply[3] == 4) accepted.getOutputStream().write(new byte[18]);
                    else if (reply.length >= 5 && reply[3] == 3) accepted.getOutputStream().write(new byte[2]);
                } catch (IOException error) {
                    throw new AssertionError(error);
                }
            });
            try (Socket client = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                client.setSoTimeout(2_000);
                GfVpnSocksProbe.connect(client, "user", "secret", "example.com", 443);
            }
            peer.get(3, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }

    private static boolean matches(byte[] actual, byte[] expected) {
        return java.util.Arrays.equals(actual, expected);
    }

    private static void skipFully(DataInputStream input, int count) throws IOException {
        byte[] discard = new byte[count];
        input.readFully(discard);
    }
}
