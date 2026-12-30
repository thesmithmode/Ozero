package ru.ozero.enginegfvpn;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.os.Build;
import gfvpnclient.CaptchaCallback;
import gfvpnclient.NetworkDNSCallback;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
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

    public static final class FakeApi {
        private static NetworkDNSCallback dns;
        private static CaptchaCallback captcha;

        public static void setNetworkDNSCallback(NetworkDNSCallback callback) { dns = callback; }
        public static void setCaptchaCallback(CaptchaCallback callback) { captcha = callback; }
    }

    @After public void clearCallbacks() {
        FakeApi.dns = null;
        FakeApi.captcha = null;
    }

    @Test public void underlyingDnsCallbackReadsCurrentPhysicalNetworkAndRejectsOtherMethods() throws Throwable {
        install("installNetworkDnsCallback");
        NetworkDNSCallback dns = FakeApi.dns;
        assertNotNull(dns);
        verifyObjectContract(dns, "gfVPN underlying DNS callback");
        assertEquals(GfVpnNetworkDns.current(RuntimeEnvironment.getApplication()), dns.getNetworkDNSServers());
        assertThrows(UnsupportedOperationException.class, dns::unknown);
        assertTrue(events.isEmpty());
    }

    @Test public void captchaCallbackForwardsResolutionAndDoesNotExposeChallengeInDescription() throws Throwable {
        install("installCaptchaCallback");
        CaptchaCallback captcha = FakeApi.captcha;
        assertNotNull(captcha);
        verifyObjectContract(captcha, "gfVPN manual CAPTCHA callback");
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

    private void install(String methodName) throws Exception {
        Method method = GfVpnSdk.class.getDeclaredMethod(methodName, ClassLoader.class, Class.class);
        method.setAccessible(true);
        method.invoke(sdk, FakeApi.class.getClassLoader(), FakeApi.class);
    }

    private void verifyObjectContract(Object proxy, String name) throws Throwable {
        assertEquals(name, proxy.toString());
        assertEquals(System.identityHashCode(proxy), proxy.hashCode());
        assertTrue(proxy.equals(proxy));
        assertFalse(proxy.equals(null));
        assertFalse(proxy.equals(new Object()));
        Method equals = Object.class.getMethod("equals", Object.class);
        assertEquals(false, Proxy.getInvocationHandler(proxy).invoke(proxy, equals, null));
        assertEquals(false, Proxy.getInvocationHandler(proxy).invoke(proxy, equals, new Object[0]));
    }
}
