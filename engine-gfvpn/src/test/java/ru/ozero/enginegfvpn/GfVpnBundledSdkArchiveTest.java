package ru.ozero.enginegfvpn;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.AssetManager;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.After;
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
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;
import org.robolectric.shadows.ShadowBuild;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class GfVpnBundledSdkArchiveTest {
    private static final String DIRECTORY = "gfvpn-sdk-bundled-v1";
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private final File source = new File(System.getProperty(
        "ozero.gfvpn.sdkArchive", "vendor/runtime-bundle-1.0.6.zip"));
    private final boolean sdkFree = "true".equals(System.getProperty("ozero.gfvpn.unitTestsOnly"))
        && Files.notExists(source.toPath());
    private String[] originalAbis;
    private File files;
    @After public void closeBundle() throws IOException {
        StreamingAsset.fixture = null;
        if (StreamingAsset.bundle != null) {
            StreamingAsset.bundle.close();
            StreamingAsset.bundle = null;
        }
    }

    // Robolectric loads a mounted asset into heap on first read. Mount only the
    // entry names and stream their contents from the verified ZIP on demand.
    @Implements(AssetManager.AssetInputStream.class)
    public static class StreamingAsset {
        private static AssetManager fixture;
        private static ZipFile bundle;
        @RealObject private AssetManager.AssetInputStream asset;
        private InputStream input;

        private InputStream stream() throws IOException {
            if (fixture == null || ReflectionHelpers.getField(asset, "this$0") != fixture) return null;
            if (input == null) {
                byte[] key = new byte[asset.available()];
                int count = directRead(key, 0, key.length);
                if (count != key.length) throw new IOException("Incomplete fixture key");
                String name = new String(key, java.nio.charset.StandardCharsets.UTF_8);
                ZipEntry entry = bundle.getEntry(name);
                if (entry == null) throw new java.io.FileNotFoundException(name);
                input = bundle.getInputStream(entry);
            }
            return input;
        }

        private int directRead(byte[] bytes, int offset, int length) {
            return Shadow.directlyOn(asset, AssetManager.AssetInputStream.class, "read",
                from(byte[].class, bytes), from(int.class, offset), from(int.class, length));
        }

        @Implementation protected int read() throws IOException {
            InputStream source = stream();
            if (source != null) return source.read();
            return Shadow.directlyOn(asset, AssetManager.AssetInputStream.class, "read");
        }

        @Implementation protected int read(byte[] bytes) throws IOException {
            return read(bytes, 0, bytes.length);
        }

        @Implementation protected int read(byte[] bytes, int offset, int length) throws IOException {
            InputStream source = stream();
            return source == null ? directRead(bytes, offset, length) : source.read(bytes, offset, length);
        }

        @Implementation protected void close() throws IOException {
            try {
                if (input != null) input.close();
            } finally {
                Shadow.directlyOn(asset, AssetManager.AssetInputStream.class, "close");
            }
        }
    }

    @Before public void setUp() throws Exception {
        originalAbis = Build.SUPPORTED_64_BIT_ABIS;
        ShadowBuild.setSupported64BitAbis(new String[]{"arm64-v8a"});
        files = folder.newFolder("files");
    }

    @After public void restoreBuild() {
        ShadowBuild.setSupported64BitAbis(originalAbis);
    }

    @Test public void availabilityRequiresCompatibleAbiAndBothNonemptyAssets() throws Exception {
        assertFalse(GfVpnBundledSdk.isAvailable(context(-1, 1)));
        assertFalse(GfVpnBundledSdk.isAvailable(context(1, -1)));
        assertFalse(GfVpnBundledSdk.isAvailable(context(0, 1)));
        assertFalse(GfVpnBundledSdk.isAvailable(context(1, 0)));
        Context complete = context(1, 1);
        assertTrue(GfVpnBundledSdk.isAvailable(complete));
        ShadowBuild.setSupported64BitAbis(new String[]{"x86_64"});
        assertFalse(GfVpnBundledSdk.isAvailable(complete));
        assertEquals("Bundled gfVPN SDK unavailable", failure(complete));
        assertEquals(0, files.list().length);
    }

    @Test public void truncatedArchiveReapsKnownStaleFilesAndNeverPublishesPartialSdk() throws Exception {
        File target = new File(files, DIRECTORY);
        File stage = new File(files, DIRECTORY + "-stage-old");
        File unrelated = new File(files, DIRECTORY + "-backup");
        assertTrue(target.mkdir());
        assertTrue(stage.mkdir());
        assertTrue(unrelated.mkdir());
        assertTrue(new File(target, "classes.dex").createNewFile());
        assertTrue(new File(stage, "libgojni.so").createNewFile());

        assertEquals("Invalid bundled SDK size", failure(context(70_000, 1)));
        assertFalse(target.exists());
        assertFalse(stage.exists());
        assertTrue(unrelated.isDirectory());
        assertEquals(1, files.list().length);
    }

    @Test public void oversizedDexIsRejectedAndStagingDirectoryIsRemoved() throws Exception {
        assertEquals("Invalid bundled SDK size", failure(context(5_377_537, 1)));
        assertEquals(0, files.list().length);
    }

    @Test public void correctSizeWithWrongContentCannotBePublished() throws Exception {
        String error = failure(context(5_377_536, 1));
        assertTrue(error, error.equals("SDK SHA-256 mismatch") || error.equals("SDK file missing or writable"));
        assertEquals(0, files.list().length);
    }

    @Test public void unknownStagedFilesArePreservedAndBlockInstallation() throws Exception {
        File stage = new File(files, DIRECTORY + "-stage-other");
        assertTrue(stage.mkdir());
        File unknown = new File(stage, "keep");
        assertTrue(unknown.createNewFile());
        assertEquals("Cannot remove stale SDK directory", failure(context(1, 1)));
        assertTrue(unknown.isFile());
        assertEquals(1, files.list().length);
    }

    @Test public void nonemptyDirectoryInPlaceOfAnSdkFileIsNotRecursivelyDeleted() throws Exception {
        File unexpected = new File(files, DIRECTORY + "/classes.dex");
        assertTrue(unexpected.mkdirs());
        File retained = new File(unexpected, "keep");
        assertTrue(retained.createNewFile());
        assertEquals("Cannot remove stale SDK file", failure(context(1, 1)));
        assertTrue(retained.isFile());
    }

    @Test public void nonDirectoryFilesRootRejectsStagingThenAllowsRetry() throws Exception {
        Context input = context(1, 1);
        File usable = files;
        files = folder.newFile("blocked-root");
        assertEquals("Cannot create gfVPN SDK staging directory", failure(input));
        assertTrue(files.isFile());
        files = usable;
        assertEquals("Invalid bundled SDK size", failure(input));
        assertEquals(0, usable.list().length);
    }

    @Config(shadows = StreamingAsset.class)
    @Test public void pinnedArchivePublishesReadOnlyFilesReusesCacheAndRejectsBlockedCodeCache() throws Exception {
        AssetManager assets = pinnedAssets();
        Context isolated = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public AssetManager getAssets() { return assets; }
            @Override public File getFilesDir() { return files; }
            // Stop before constructing a class loader. This test never loads DEX or JNI.
            @Override public File getCodeCacheDir() { throw new SecurityException("cache access denied"); }
        };
        if (sdkFree) {
            assertFalse(GfVpnBundledSdk.isAvailable(isolated));
            assertEquals("Bundled gfVPN SDK unavailable", failure(isolated));
            GfVpnSdk sdk = new GfVpnSdk(isolated, ignored -> {});
            GfVpnSdk.StartupFailure failure = assertThrows(GfVpnSdk.StartupFailure.class,
                () -> sdk.start("RU", "test", ru.ozero.enginescore.settings.GfVpnOptions.DEFAULT));
            assertEquals("LOAD_SDK: IOException", failure.getMessage());
            assertThrows(IOException.class, sdk::requireSession);
            assertEquals(0, files.list().length);
            return;
        }
        File target = GfVpnBundledSdk.prepare(isolated);
        assertEquals(new File(files, DIRECTORY), target);
        File dex = new File(target, "classes.dex");
        File library = new File(target, "libgojni.so");
        assertEquals(5_377_536L, dex.length());
        assertEquals(75_485_264L, library.length());
        assertFalse(dex.canWrite());
        assertFalse(library.canWrite());
        assertEquals(1, files.list().length);
        // An intact cache needs no extraction, even if an old stage cannot be reaped.
        File abandoned = new File(files, DIRECTORY + "-stage-unrelated");
        assertTrue(abandoned.mkdir());
        assertTrue(new File(abandoned, "keep").createNewFile());
        assertEquals(target, GfVpnBundledSdk.prepare(isolated));
        GfVpnSdk sdk = new GfVpnSdk(isolated, ignored -> {});
        GfVpnSdk.StartupFailure failure = assertThrows(GfVpnSdk.StartupFailure.class,
            () -> sdk.start("RU", "test", ru.ozero.enginescore.settings.GfVpnOptions.DEFAULT));
        assertEquals("LOAD_SDK: SecurityException", failure.getMessage());
        assertThrows(IOException.class, sdk::requireSession);
        assertTrue(abandoned.isDirectory());
    }

    @Config(shadows = StreamingAsset.class)
    @Test public void racingPublicationPreservesExistingTargetAndRemovesItsOwnStage() throws Exception {
        AssetManager assets = pinnedAssets();
        File target = new File(files, DIRECTORY);
        File owner = new File(target, "keep");
        Context racing = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public File getFilesDir() { return files; }
            @Override public AssetManager getAssets() {
                File[] stages = files.listFiles((dir, name) -> name.startsWith(DIRECTORY + "-stage-"));
                if (stages != null && stages.length != 0 && !target.exists()) {
                    assertTrue(target.mkdir());
                    assertTrue(owner.mkdir());
                }
                return assets;
            }
        };
        if (sdkFree) {
            assertTrue(target.mkdir());
            assertTrue(owner.mkdir());
            assertEquals("Bundled gfVPN SDK unavailable", failure(racing));
            assertTrue(owner.isDirectory());
            assertEquals(1, files.list().length);
            return;
        }
        assertEquals("Cannot publish gfVPN SDK", failure(racing));
        assertTrue(owner.isDirectory());
        assertEquals(1, files.list().length);
    }

    private AssetManager pinnedAssets() throws Exception {
        if (sdkFree) return archive(folder.newFile(), -1, -1);
        assertTrue("Missing pinned archive: " + source, source.isFile());
        assertEquals(29_546_886L, source.length());
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream input = Files.newInputStream(source.toPath())) {
            byte[] buffer = new byte[65536];
            for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
        }
        assertEquals("5ea19579e5eb0e4e0240f9977bff5e87ebf3c804c8cfc547109326cce04abd03",
            HexFormat.of().formatHex(digest.digest()));
        File apk = folder.newFile();
        try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(apk))) {
            for (String name : new String[]{"classes.dex", "libgojni.so"}) {
                output.putNextEntry(new ZipEntry("assets/gfvpn-sdk/" + name));
                output.write(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        AssetManager assets = mount(apk);
        StreamingAsset.bundle = new ZipFile(source);
        StreamingAsset.fixture = assets;
        return assets;
    }

    private static String failure(Context context) {
        return assertThrows(IOException.class, () -> GfVpnBundledSdk.prepare(context)).getMessage();
    }

    private Context context(int dexBytes, int libBytes) throws Exception {
        AssetManager assets = archive(folder.newFile(), dexBytes, libBytes);
        return new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public AssetManager getAssets() { return assets; }
            @Override public File getFilesDir() { return files; }
        };
    }

    static AssetManager archive(File apk, int dexBytes, int libBytes) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            entry(zip, "classes.dex", dexBytes);
            entry(zip, "libgojni.so", libBytes);
            entry(zip, "fixture", 1);
        }
        return mount(apk);
    }

    private static AssetManager mount(File apk) throws Exception {
        AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance();
        int cookie = (int) AssetManager.class.getMethod("addAssetPath", String.class)
            .invoke(assets, apk.getAbsolutePath());
        assertTrue("fixture archive was not mounted", cookie > 0);
        return assets;
    }

    private static void entry(ZipOutputStream zip, String name, int size) throws IOException {
        if (size < 0) return;
        zip.putNextEntry(new ZipEntry("assets/gfvpn-sdk/" + name));
        zip.write(new byte[size]);
        zip.closeEntry();
    }
}
