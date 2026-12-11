package ru.ozero.enginegfvpn;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.ConnectivityManager.NetworkCallback;
import android.net.NetworkRequest;
import android.os.Looper;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowConnectivityManager;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE,
    shadows = GfVpnNetworkObservationRecoveryTest.RestrictedNetworks.class)
public final class GfVpnNetworkObservationRecoveryTest {
    @Implements(ConnectivityManager.class)
    public static class RestrictedNetworks extends ShadowConnectivityManager {
        boolean denyPhysical;
        boolean denyDefault;

        @Implementation
        @Override protected void registerNetworkCallback(NetworkRequest request, NetworkCallback callback) {
            if (denyPhysical) throw new SecurityException("physical network restriction");
            super.registerNetworkCallback(request, callback);
        }

        @Implementation
        @Override protected void registerDefaultNetworkCallback(NetworkCallback callback) {
            if (denyDefault) throw new SecurityException("default network restriction");
            super.registerDefaultNetworkCallback(callback);
        }
    }

    @Test public void survivingCallbackRemainsUsableAndAReconnectedEngineRetriesBothRegistrations() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        RestrictedNetworks networks = (RestrictedNetworks) shadowOf(app.getSystemService(ConnectivityManager.class));
        Set<NetworkCallback> baseline = new HashSet<>(networks.getNetworkCallbacks());
        GfVpnEngine engine = new GfVpnEngine(app, null);
        Method observe = GfVpnEngine.class.getDeclaredMethod("observeNetworks", GfVpnRuntime.class);
        Method reset = GfVpnEngine.class.getDeclaredMethod("reset");
        observe.setAccessible(true);
        reset.setAccessible(true);
        for (int mask : new int[]{3, 1, 2, 0}) {
            networks.denyPhysical = (mask & 1) != 0;
            networks.denyDefault = (mask & 2) != 0;
            GfVpnRuntime owner = new GfVpnRuntime(app);
            try {
                observe.invoke(engine, owner);
                assertEquals(!networks.denyPhysical, read(engine, "callback") != null);
                assertEquals(!networks.denyDefault, read(engine, "defaultCallback") != null);
                assertEquals(mask != 3, read(engine, "networkChanges") != null);
                assertEquals(baseline.size() + 2 - Integer.bitCount(mask), networks.getNetworkCallbacks().size());
            } finally {
                reset.invoke(engine);
                owner.close();
                shadowOf(Looper.getMainLooper()).idle();
            }
            assertNull(read(engine, "networkChanges"));
            assertEquals(baseline, networks.getNetworkCallbacks());
        }
    }

    private Object read(GfVpnEngine engine, String name) throws Exception {
        Field field = GfVpnEngine.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(engine);
    }
}
