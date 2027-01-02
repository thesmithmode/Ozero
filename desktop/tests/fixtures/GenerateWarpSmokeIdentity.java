import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.XECPrivateKey;
import java.security.interfaces.XECPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/** CI-only: publish a public binding; send the temporary identity only to the caller's private pipe. */
class GenerateWarpSmokeIdentity {
    public static void main(String[] args) throws Exception {
        var generator = KeyPairGenerator.getInstance("X25519");
        var secret = ((XECPrivateKey) generator.generateKeyPair().getPrivate()).getScalar().orElseThrow();
        var peer = ((XECPublicKey) generator.generateKeyPair().getPublic()).getU().toByteArray();
        var raw = new byte[32];
        for (int i = 0; i < Math.min(raw.length, peer.length); i++) raw[i] = peer[peer.length - 1 - i];
        var identity = (Base64.getEncoder().encodeToString(secret) + "\n" + Base64.getEncoder().encodeToString(raw))
            .getBytes(StandardCharsets.US_ASCII);
        try {
            var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity));
            Files.writeString(Path.of(args[0]), digest, StandardOpenOption.CREATE_NEW);
            System.out.write(identity);
            System.out.flush();
        } finally {
            Arrays.fill(secret, (byte) 0);
            Arrays.fill(identity, (byte) 0);
        }
    }
}
