package ru.ozero.enginegfvpn;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class GfVpnTunCleanupTest {
    @Rule public TemporaryFolder cache = new TemporaryFolder();
    private GfVpnTun tun;
    private File directory;
    private final GfVpnSdk.Session session = new GfVpnSdk.Session(1080, "user", "pass");

    @Before public void setUp() {
        Context context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public File getCacheDir() { return cache.getRoot(); }
        };
        tun = new GfVpnTun(context);
        directory = new File(cache.getRoot(), "gfvpn-tun");
    }

    @Test public void setupRejectsCacheFileAndNonRemovableStaleConfiguration() throws Exception {
        assertTrue(directory.createNewFile());
        assertEquals("Cannot create TUN directory", startFailure());
        assertTrue(directory.delete());
        File stale = new File(directory, "hev-stale.yaml");
        assertTrue(stale.mkdirs());
        assertTrue(new File(stale, "keep").createNewFile());
        assertEquals("Cannot clear stale HEV configuration", startFailure());
        assertTrue(stale.isDirectory());
    }

    @Test public void invalidSessionStillReapsOnlyRecognizedStaleFiles() throws Exception {
        GfVpnSdk.Session invalid = new GfVpnSdk.Session(0, "user", "pass");
        assertThrows(IllegalArgumentException.class, () -> tun.start(null, invalid));
        assertTrue(directory.isDirectory());
        File stale = new File(directory, "hev-stale.yaml");
        File otherYaml = new File(directory, "other.yaml");
        File otherExtension = new File(directory, "hev-other.txt");
        assertTrue(stale.createNewFile());
        assertTrue(otherYaml.createNewFile());
        assertTrue(otherExtension.createNewFile());
        assertThrows(IllegalArgumentException.class, () -> tun.start(null, invalid));
        assertFalse(stale.exists());
        assertTrue(otherYaml.exists());
        assertTrue(otherExtension.exists());
        assertEquals("HEV not attached", assertThrows(IOException.class, tun::counters).getMessage());
    }

    @Test public void stopReleasesPartiallyAttachedDescriptorAndConfigurationOnce() throws Exception {
        File config = cache.newFile("partial.yaml");
        try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(cache.newFile(), ParcelFileDescriptor.MODE_READ_WRITE)) {
            java.io.FileDescriptor original = descriptor.getFileDescriptor();
            assertTrue(original.valid());
            set("attached", descriptor);
            set("configuration", config);
            assertEquals("TUN already attached", startFailure());
            tun.stop();
            assertFalse(config.exists());
            assertFalse(original.valid());
            tun.stop();
            assertEquals("HEV not attached", assertThrows(IOException.class, tun::counters).getMessage());
        }
    }

    @Test public void startedWithoutDescriptorRejectsStatsAndReattachment() throws Exception {
        set("started", true);
        assertEquals("TUN already attached", startFailure());
        assertEquals("HEV not attached", assertThrows(IOException.class, tun::counters).getMessage());
    }

    private String startFailure() {
        return assertThrows(IOException.class, () -> tun.start(null, session)).getMessage();
    }

    private void set(String name, Object value) throws Exception {
        Field field = GfVpnTun.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(tun, value);
    }
}
