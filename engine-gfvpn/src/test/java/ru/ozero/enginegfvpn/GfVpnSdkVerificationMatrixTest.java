package ru.ozero.enginegfvpn;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class GfVpnSdkVerificationMatrixTest {
    @TempDir
    Path directory;

    @Test
    void missing_directory_and_writable_inputs_are_rejected() throws Exception {
        File missing = directory.resolve("missing.dex").toFile();
        IOException missingFailure = assertThrows(IOException.class, () -> GfVpnSdk.verify(missing, sha(new byte[0])));
        assertEquals("SDK file missing or writable", missingFailure.getMessage());

        File folder = Files.createDirectory(directory.resolve("folder")).toFile();
        IOException directoryFailure = assertThrows(IOException.class, () -> GfVpnSdk.verify(folder, sha(new byte[0])));
        assertEquals("SDK file missing or writable", directoryFailure.getMessage());

        File writable = Files.write(directory.resolve("writable.dex"), new byte[] {1, 2, 3}).toFile();
        assertTrue(writable.canWrite());
        IOException writableFailure = assertThrows(
            IOException.class,
            () -> GfVpnSdk.verify(writable, sha(new byte[] {1, 2, 3}))
        );
        assertEquals("SDK file missing or writable", writableFailure.getMessage());
    }

    @Test
    void verifies_matching_digest_across_multiple_read_buffer_chunks() throws Exception {
        byte[] content = new byte[150_001];
        for (int index = 0; index < content.length; index++) content[index] = (byte) (index * 37);
        File file = Files.write(directory.resolve("large.dex"), content).toFile();
        makeReadOnly(file);

        GfVpnSdk.verify(file, sha(content));
    }

    @Test
    void rejects_mismatched_digest_after_reading_the_complete_file() throws Exception {
        byte[] content = new byte[70_000];
        for (int index = 0; index < content.length; index++) content[index] = (byte) (index * 13 + 5);
        File file = Files.write(directory.resolve("mismatch.dex"), content).toFile();
        makeReadOnly(file);
        String expected = sha(content);
        char replacement = expected.charAt(expected.length() - 1) == '0' ? '1' : '0';
        String incorrect = expected.substring(0, expected.length() - 1) + replacement;

        IOException failure = assertThrows(IOException.class, () -> GfVpnSdk.verify(file, incorrect));

        assertEquals("SDK SHA-256 mismatch", failure.getMessage());
    }

    private static void makeReadOnly(File file) {
        assertTrue(file.setReadOnly());
        assumeFalse(file.canWrite());
    }

    private static String sha(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte value : digest) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }
}
