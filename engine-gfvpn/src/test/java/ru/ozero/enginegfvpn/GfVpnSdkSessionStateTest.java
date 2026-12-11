package ru.ozero.enginegfvpn;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.IOException;
import java.lang.reflect.Field;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GfVpnSdkSessionStateTest {
    private GfVpnSdk sdk;

    @BeforeEach
    void setUp() {
        sdk = new GfVpnSdk(new TestContext(), ignored -> {});
        FakeApi.reset();
    }

    @Test
    void operationsBeforeSdkLoadAreNoOpsAndSessionOperationsFailClosed() throws Exception {
        sdk.dismissCaptcha();
        sdk.networkChanged();
        sdk.stop();

        assertEquals(0, FakeApi.dismissCalls);
        assertEquals(0, FakeApi.networkChangedCalls);
        assertEquals(0, FakeApi.stopCalls);
        assertThrows(IOException.class, sdk::requireSession);
        assertThrows(IllegalStateException.class, sdk::probe);
    }

    @Test
    void activeSessionDelegatesSdkCallbacksAndStopClearsSessionState() throws Exception {
        GfVpnSdk.Session session = new GfVpnSdk.Session(1080, "user", "secret");
        set("api", FakeApi.class);
        set("active", true);
        set("session", session);

        sdk.dismissCaptcha();
        sdk.networkChanged();
        assertSame(session, sdk.requireSession());
        sdk.stop();

        assertEquals(1, FakeApi.dismissCalls);
        assertEquals(1, FakeApi.networkChangedCalls);
        assertEquals(1, FakeApi.stopCalls);
        assertThrows(IOException.class, sdk::requireSession);
    }

    @Test
    void activeSdkWithoutValidatedSessionCannotBeUsed() throws Exception {
        set("api", FakeApi.class);
        set("active", true);

        assertThrows(IOException.class, sdk::requireSession);
        assertThrows(IllegalStateException.class, sdk::probe);
    }

    @Test
    void failedNativeStopKeepsSessionMarkedActiveForFailureHandling() throws Exception {
        GfVpnSdk.Session session = new GfVpnSdk.Session(1080, "user", "secret");
        set("api", FakeApi.class);
        set("active", true);
        set("session", session);
        FakeApi.stopFailure = true;

        assertThrows(java.lang.reflect.InvocationTargetException.class, sdk::stop);

        assertSame(session, sdk.requireSession());
        assertEquals(1, FakeApi.stopCalls);
    }

    private void set(String name, Object value) throws Exception {
        Field field = GfVpnSdk.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(sdk, value);
    }

    public static final class FakeApi {
        static int dismissCalls;
        static int networkChangedCalls;
        static int stopCalls;
        static boolean stopFailure;

        public static void vktDismissPendingCaptcha() {
            dismissCalls++;
        }

        public static void networkChanged() {
            networkChangedCalls++;
        }

        public static void stop() throws IOException {
            stopCalls++;
            if (stopFailure) throw new IOException("native stop failed");
        }

        static void reset() {
            dismissCalls = 0;
            networkChangedCalls = 0;
            stopCalls = 0;
            stopFailure = false;
        }
    }

    private static final class TestContext extends ContextWrapper {
        TestContext() {
            super(null);
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }
    }
}
