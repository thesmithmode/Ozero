package ru.ozero.enginegfvpn;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.os.Build;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import ru.ozero.enginescore.settings.GfVpnOptions;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class GfVpnSdkCallbackTest {
    private final List<String> events = new ArrayList<>();
    private final GfVpnSdk sdk = new GfVpnSdk(RuntimeEnvironment.getApplication(), events::add);

    public interface Callback {
        String getNetworkDNSServers();
        void onCaptchaRequired(String url);
        void onCaptchaResolved();
        void unknown();
    }

    @Test public void underlyingDnsCallbackReadsCurrentPhysicalNetworkAndRejectsOtherMethods() throws Exception {
        Callback dns = callback("gfVPN underlying DNS callback");
        assertEquals(GfVpnNetworkDns.current(RuntimeEnvironment.getApplication()), dns.getNetworkDNSServers());
        assertThrows(UnsupportedOperationException.class, dns::unknown);
        assertTrue(events.isEmpty());
    }

    @Test public void captchaCallbackForwardsResolutionAndDoesNotExposeChallengeInDescription() throws Exception {
        Callback captcha = callback("gfVPN manual CAPTCHA callback");
        captcha.onCaptchaRequired("http://localhost:1234/");
        assertEquals("http://localhost:1234/", events.get(0));
        assertEquals("gfVPN manual CAPTCHA callback", captcha.toString());
        captcha.onCaptchaResolved();
        assertEquals(2, events.size());
        assertNull(events.get(1));
        assertThrows(UnsupportedOperationException.class, captcha::unknown);
    }

    @Test public void missingSdkAndIncompatibleAbiReportOnlyLoadingStage() {
        // System assets are independent of whether the app build bundles the optional SDK.
        Context noSdk = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public AssetManager getAssets() { return Resources.getSystem().getAssets(); }
        };
        GfVpnSdk missingSdk = new GfVpnSdk(noSdk, events::add);
        String[] abis = Build.SUPPORTED_64_BIT_ABIS;
        try {
            for (String abi : new String[]{"x86_64", "arm64-v8a"}) {
                ShadowBuild.setSupported64BitAbis(new String[]{abi});
                GfVpnSdk.StartupFailure failure = assertThrows(GfVpnSdk.StartupFailure.class,
                    () -> missingSdk.start("RU", "client", GfVpnOptions.DEFAULT));
                assertEquals("LOAD_SDK: IOException", failure.getMessage());
                assertThrows(IOException.class, missingSdk::requireSession);
            }
        } finally {
            ShadowBuild.setSupported64BitAbis(abis);
        }
    }

    private Callback callback(String name) throws Exception {
        for (Method handler : GfVpnSdk.class.getDeclaredMethods()) {
            if (!handler.isSynthetic() || !handler.getName().startsWith("lambda$install")) continue;
            handler.setAccessible(true);
            Callback proxy = (Callback) Proxy.newProxyInstance(Callback.class.getClassLoader(),
                new Class<?>[]{Callback.class}, (target, method, args) -> {
                    try {
                        return handler.invoke(sdk, target, method, args);
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    }
                });
            if (!name.equals(proxy.toString())) continue;
            assertEquals(System.identityHashCode(proxy), proxy.hashCode());
            assertTrue(proxy.equals(proxy));
            assertFalse(proxy.equals(null));
            assertFalse(proxy.equals(new Object()));
            Method equals = Object.class.getMethod("equals", Object.class);
            assertEquals(false, handler.invoke(sdk, proxy, equals, null));
            assertEquals(false, handler.invoke(sdk, proxy, equals, new Object[0]));
            return proxy;
        }
        throw new AssertionError("Missing callback: " + name);
    }
}
