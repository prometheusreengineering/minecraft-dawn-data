package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;

/** The JDK's trusted CAs plus the replay's CA, as one trust store. */
final class TrustStores {
    static final char[] PASSWORD = "changeit".toCharArray();
    static final String ALIAS = "prometheus-replay-ca";

    private TrustStores() {}

    /** {@code java.home}'s cacerts, the store the default TrustManagerFactory reads when no other is set. */
    static Path jdkCacerts() {
        return Paths.get(System.getProperty("java.home"), "lib", "security", "cacerts");
    }

    static KeyStore merge(Path cacerts, Path caPem) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        try (InputStream in = Files.newInputStream(cacerts)) {
            store.load(in, PASSWORD);
        }
        Certificate ca;
        try (InputStream in = Files.newInputStream(caPem)) {
            ca = CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        store.setCertificateEntry(ALIAS, ca);
        return store;
    }

    static void write(KeyStore store, Path file) throws IOException, GeneralSecurityException {
        try (OutputStream out = Files.newOutputStream(file)) {
            store.store(out, PASSWORD);
        }
    }
}
