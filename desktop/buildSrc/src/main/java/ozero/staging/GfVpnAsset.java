package ozero.staging;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Build-only downloader for the three pinned Linux gfVPN resources. */
public final class GfVpnAsset {
    private GfVpnAsset() {}

    public static void stage(String url, String sha256, Path target) throws IOException, InterruptedException {
        stage(URI.create(url).toURL(), sha256, target, 256L << 20, 120_000, 500);
    }

    static void stage(URL url, String sha256, Path target, long maxBytes, int budgetMs, int backoffMs)
            throws IOException, InterruptedException {
        if (Files.isRegularFile(target) && Files.size(target) > 0 && Files.size(target) <= maxBytes) {
            try (InputStream in = Files.newInputStream(target)) {
                if (sha256.equals(digestOf(in))) return;
            }
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        for (int attempt = 1; ; attempt++) {
            try {
                fetchOnce(url, sha256, target, maxBytes, deadline);
                return;
            } catch (TransientStatus | SocketTimeoutException failure) {
                if (attempt >= 3) throw failure;
                long delay = (long) backoffMs * attempt;
                if (remainingMs(deadline) <= delay) throw failure;
                System.err.printf("Retrying %s after %s (attempt %d/3)%n", target.getFileName(), failure, attempt + 1);
                Thread.sleep(delay);
            }
        }
    }

    private static void fetchOnce(URL url, String sha256, Path target, long maxBytes, long deadline)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setUseCaches(false);
            connection.setConnectTimeout(Math.min(10_000, remainingMs(deadline)));
            connection.setReadTimeout(Math.min(30_000, remainingMs(deadline)));
            int status = connection.getResponseCode();
            if (status == 502 || status == 503 || status == 504) throw new TransientStatus(status);
            if (status != HttpURLConnection.HTTP_OK) throw new IOException("Unexpected HTTP " + status);
            long length = connection.getContentLengthLong();
            if (length == 0 || length > maxBytes) throw new IOException("Invalid asset length: " + length);

            Path partial = Files.createTempFile(target.getParent(), target.getFileName() + "-", ".part");
            try {
                MessageDigest digest = newDigest();
                long total = 0;
                try (InputStream in = connection.getInputStream(); OutputStream out = Files.newOutputStream(partial)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int count; (count = in.read(buffer)) != -1; ) {
                        remainingMs(deadline);
                        total += count;
                        if (total > maxBytes) throw new IOException("Asset exceeds size limit");
                        digest.update(buffer, 0, count);
                        out.write(buffer, 0, count);
                    }
                }
                remainingMs(deadline);
                if (total == 0 || (length >= 0 && total != length)) throw new IOException("Asset length mismatch");
                if (!sha256.equals(HexFormat.of().formatHex(digest.digest()))) throw new IOException("SHA-256 mismatch: " + target.getFileName());
                Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(partial);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static int remainingMs(long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new IOException("gfVPN asset download time budget exhausted");
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static String digestOf(InputStream in) throws IOException {
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[64 * 1024];
        for (int count; (count = in.read(buffer)) != -1; ) digest.update(buffer, 0, count);
        return HexFormat.of().formatHex(digest.digest());
    }

    private static final class TransientStatus extends IOException {
        TransientStatus(int status) { super("HTTP " + status); }
    }
}
