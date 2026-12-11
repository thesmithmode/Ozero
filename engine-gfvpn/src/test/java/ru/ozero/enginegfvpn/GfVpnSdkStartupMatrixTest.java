package ru.ozero.enginegfvpn;

import java.io.IOException;
import java.lang.reflect.Field;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import ru.ozero.enginescore.settings.GfVpnOptions;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class GfVpnSdkStartupMatrixTest {
    private GfVpnSdk sdk;

    @Before public void setUp() throws Exception {
        sdk = new GfVpnSdk(RuntimeEnvironment.getApplication(), ignored -> {});
        set("api", Binding.class);
        set("configType", GfVpnClientDefaultsTest.FakeBinding.class);
        Binding.stops = 0;
        Binding.fail = false;
        Binding.response = new Response(1080, "user", "pass");
    }

    @Test public void invalidNativeResponsesAreRolledBackAndAllowRestart() throws Exception {
        Response providerError = new Response(1080, "user", "pass");
        providerError.error = "private provider detail";
        for (Response invalid : new Response[]{
            null, providerError, new Response(0, "u", "p"), new Response(65536, "u", "p"),
            new Response(1, null, "p"), new Response(1, "", "p"),
            new Response(1, "u", null), new Response(1, "u", "")
        }) {
            Binding.response = invalid;
            int before = Binding.stops;
            GfVpnSdk.StartupFailure failure = assertThrows(GfVpnSdk.StartupFailure.class, () -> start("RU"));
            assertEquals("VALIDATE_SESSION: IOException", failure.getMessage());
            assertEquals(before + 1, Binding.stops);
            assertThrows(IOException.class, sdk::requireSession);
        }
        Binding.response = new Response(65535, "user", "pass");
        GfVpnSdk.Session session = start("INT");
        assertEquals(65535, session.port);
        assertSame(session, sdk.requireSession());
        assertThrows(IllegalStateException.class, () -> start("RU"));
        assertSame(session, sdk.requireSession());
        sdk.stop();
        assertThrows(IOException.class, sdk::requireSession);
    }

    @Test public void configurationFailureDoesNotStopANativeSessionThatNeverStarted() {
        GfVpnSdk.StartupFailure failure = assertThrows(GfVpnSdk.StartupFailure.class, () -> start("XX"));
        assertEquals("CONFIGURE: IllegalArgumentException", failure.getMessage());
        assertEquals(0, Binding.stops);
    }

    @Test public void nativeExceptionIsSanitizedAndTheNextSessionCanStart() throws Exception {
        Binding.fail = true;
        GfVpnSdk.StartupFailure failure = assertThrows(GfVpnSdk.StartupFailure.class, () -> start("CN"));
        assertEquals("NATIVE_START: IllegalStateException", failure.getMessage());
        assertEquals(1, Binding.stops);
        Binding.fail = false;
        assertEquals(1080, start("CN").port);
        assertEquals("CN", Binding.config.values.get("locale"));
        assertEquals("client", Binding.config.values.get("id"));
        assertEquals("true", Binding.config.values.get("auth"));
        sdk.stop();
        sdk.stop();
        assertEquals(2, Binding.stops);
    }

    @Test public void failedRollbackRequestsProcessTerminationWithoutExposingEitherFailure() throws Exception {
        set("api", FailedRollback.class);
        org.robolectric.shadows.ShadowProcess.clearKilledProcesses();
        try {
            GfVpnSdk.StartupFailure failure = assertThrows(GfVpnSdk.StartupFailure.class, () -> start("RU"));
            assertEquals("NATIVE_START: IOException", failure.getMessage());
            assertEquals(true, org.robolectric.shadows.ShadowProcess.wasKilled(android.os.Process.myPid()));
            assertThrows(IOException.class, sdk::requireSession);
            assertThrows(IllegalStateException.class, sdk::probe);
        } finally {
            org.robolectric.shadows.ShadowProcess.clearKilledProcesses();
        }
    }

    public static final class FailedRollback {
        public static Response start(GfVpnClientDefaultsTest.FakeBinding input) throws IOException {
            throw new IOException("private startup failure");
        }
        public static void stop() { throw new IllegalStateException("private cleanup failure"); }
    }

    @Test public void blockedWorkDirectoryFailsBeforeNativeStartThenRecovers() throws Exception {
        java.io.File parent = java.nio.file.Files.createTempDirectory("gf-work").toFile();
        java.io.File work = new java.io.File(parent, "gfvpn-state");
        android.content.Context isolated = new android.content.ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public android.content.Context getApplicationContext() { return this; }
            @Override public java.io.File getFilesDir() { return parent; }
        };
        sdk = new GfVpnSdk(isolated, ignored -> {});
        set("api", Binding.class);
        set("configType", GfVpnClientDefaultsTest.FakeBinding.class);
        try {
            java.nio.file.Files.createFile(work.toPath());
            GfVpnSdk.StartupFailure failure = assertThrows(GfVpnSdk.StartupFailure.class, () -> start("RU"));
            assertEquals("CONFIGURE: IOException", failure.getMessage());
            assertEquals(0, Binding.stops);
            java.nio.file.Files.delete(work.toPath());
            assertEquals(1080, start("RU").port);
            sdk.stop();
            assertEquals(1, Binding.stops);
        } finally {
            java.nio.file.Files.deleteIfExists(work.toPath());
            java.nio.file.Files.deleteIfExists(parent.toPath());
        }
    }

    @Test public void reflectiveFailureWithoutCauseStillHasSafeDiagnostic() {
        GfVpnSdk.StartupFailure failure = new GfVpnSdk.StartupFailure(
            GfVpnSdk.StartupStage.CONFIGURE, new java.lang.reflect.InvocationTargetException(null));
        assertEquals("CONFIGURE: InvocationTargetException", failure.getMessage());
    }

    private GfVpnSdk.Session start(String country) throws Exception {
        return sdk.start(country, "client", GfVpnOptions.DEFAULT);
    }

    private void set(String name, Class<?> value) throws Exception {
        Field field = GfVpnSdk.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(sdk, value);
    }

    public static final class Binding {
        static int stops;
        static boolean fail;
        static Response response;
        static GfVpnClientDefaultsTest.FakeBinding config;

        public static Response start(GfVpnClientDefaultsTest.FakeBinding input) {
            config = input;
            if (fail) throw new IllegalStateException("private provider detail");
            return response;
        }

        public static void stop() { stops++; }
    }

    public static final class Response {
        private final long port;
        private final String username;
        private final String password;
        private String error;

        Response(long port, String username, String password) {
            this.port = port;
            this.username = username;
            this.password = password;
        }

        public String getError() { return error; }
        public long getPort() { return port; }
        public String getSocksUsername() { return username; }
        public String getSocksPassword() { return password; }
    }
}
