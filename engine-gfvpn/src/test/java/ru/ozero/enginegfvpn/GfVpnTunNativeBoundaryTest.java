package ru.ozero.enginegfvpn;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE, instrumentedPackages = {"hev"},
    shadows = {GfVpnTunNativeBoundaryTest.Mapped.class, GfVpnTunNativeBoundaryTest.Legacy.class,
        GfVpnTunNativeBoundaryTest.Poll.class})
public class GfVpnTunNativeBoundaryTest {
    @Rule public TemporaryFolder cache = new TemporaryFolder();
    private final GfVpnSdk.Session session = new GfVpnSdk.Session(1080, "user", "pass");
    private GfVpnTun tun;

    @Before public void setUp() {
        Context context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public File getCacheDir() { return cache.getRoot(); }
        };
        tun = new GfVpnTun(context);
        Mapped.config = null;
        Mapped.start = true;
        Mapped.stop = true;
        Mapped.running = true;
        Legacy.loaded = true;
        Legacy.stops = 0;
        Poll.events = 0;
    }

    @Test public void mappedTunnelRetainsPrivateConfigUntilShutdown() throws Exception {
        try (ParcelFileDescriptor descriptor = descriptor()) {
            FileDescriptor fd = descriptor.getFileDescriptor();
            tun.start(descriptor, session);
            assertTrue(new String(Files.readAllBytes(Mapped.config.toPath()), java.nio.charset.StandardCharsets.UTF_8).contains("mapdns:"));
            assertArrayEquals(new long[]{1, 2, 3, 4}, tun.counters());
            Mapped.running = false;
            assertEquals("gfVPN HEV stopped", assertThrows(IOException.class, tun::counters).getMessage());
            tun.stop();
            assertFalse(fd.valid());
            assertFalse(Mapped.config.exists());
        }
    }

    @Test public void descriptorHangupWhileMappedTunnelIsRunning() throws Exception {
        try (ParcelFileDescriptor descriptor = descriptor()) {
            tun.start(descriptor, session);
            // Robolectric 4.13 leaves POLLHUP at zero. Use the Android/Linux poll.h value.
            int original = OsConstants.POLLHUP;
            try {
                ReflectionHelpers.setStaticField(OsConstants.class, "POLLHUP", 0x10);
                assertEquals(0x10, OsConstants.POLLHUP);
                Poll.events = (short) OsConstants.POLLHUP;
                assertEquals("TUN descriptor unavailable", assertThrows(IOException.class, tun::counters).getMessage());
            } finally {
                ReflectionHelpers.setStaticField(OsConstants.class, "POLLHUP", original);
                tun.stop();
            }
        }
    }

    @Test public void failedNativeStartStillAllowsDescriptorAndConfigCleanup() throws Exception {
        Mapped.start = false;
        try (ParcelFileDescriptor descriptor = descriptor()) {
            IOException failed = assertThrows(IOException.class, () -> tun.start(descriptor, session));
            assertEquals("HEV startup failed", failed.getMessage());
            assertEquals("gfVPN HEV refused to start", failed.getCause().getMessage());
            assertTrue(Mapped.config.exists());
            tun.stop();
            assertFalse(Mapped.config.exists());
        }
    }

    @Test public void failedStopStillRemovesConfigAndReleasesDescriptor() throws Exception {
        Mapped.stop = false;
        try (ParcelFileDescriptor descriptor = descriptor()) {
            FileDescriptor fd = descriptor.getFileDescriptor();
            tun.start(descriptor, session);
            assertEquals("gfVPN HEV failed to stop", assertThrows(IOException.class, tun::stop).getMessage());
            assertFalse(fd.valid());
            assertFalse(Mapped.config.exists());
            tun.stop();
        }
    }

    @Test public void legacyBackendRequiresLoadedLibraryAndDoesNotUseMappedDns() throws Exception {
        Field mapped = GfVpnTun.class.getDeclaredField("mapDns");
        mapped.setAccessible(true);
        mapped.setBoolean(tun, false);
        try (ParcelFileDescriptor descriptor = descriptor()) {
            Legacy.loaded = false;
            IOException error = assertThrows(IOException.class, () -> tun.start(descriptor, session));
            assertEquals("Ozero HEV unavailable", error.getMessage());
            Legacy.loaded = true;
            tun.start(descriptor, session);
            assertFalse(new String(Files.readAllBytes(Mapped.config.toPath()), java.nio.charset.StandardCharsets.UTF_8).contains("mapdns:"));
            assertArrayEquals(new long[]{4, 3, 2, 1}, tun.counters());
            descriptor.close();
            assertEquals("TUN descriptor closed", assertThrows(IOException.class, tun::counters).getMessage());
            tun.stop();
            tun.stop();
            assertEquals(1, Legacy.stops);
            assertFalse(Mapped.config.exists());
        }
    }

    private ParcelFileDescriptor descriptor() throws Exception {
        return ParcelFileDescriptor.open(cache.newFile(), ParcelFileDescriptor.MODE_READ_WRITE);
    }

    @Implements(value = hev.htproxy.TProxyService.class, isInAndroidSdk = false)
    public static class Mapped {
        static boolean start;
        static boolean stop;
        static boolean running;
        static File config;

        @Implementation protected static void __staticInitializer__() { }
        @Implementation protected static boolean TProxyStartService(String path, int fd) {
            config = new File(path);
            return start;
        }
        @Implementation protected static boolean TProxyStopService() { return stop; }
        @Implementation protected static boolean TProxyIsRunning() { return running; }
        @Implementation protected static long[] TProxyGetStats() { return new long[]{1, 2, 3, 4}; }
    }

    @Implements(value = hev.TProxyService.class, isInAndroidSdk = false)
    public static class Legacy {
        static boolean loaded;
        static int stops;

        @Implementation protected static void loadOnce() { }
        @Implementation protected static boolean getLibraryLoaded() { return loaded; }
        @Implementation protected static void TProxyStartService(String path, int fd) { Mapped.config = new File(path); }
        @Implementation protected static void TProxyStopService() { stops++; }
        @Implementation protected static long[] TProxyGetStats() { return new long[]{4, 3, 2, 1}; }
    }

    @Implements(Os.class)
    public static class Poll {
        static short events;
        @Implementation protected static int poll(StructPollfd[] descriptors, int timeout) {
            descriptors[0].revents = events;
            return events == 0 ? 0 : 1;
        }
    }
}
