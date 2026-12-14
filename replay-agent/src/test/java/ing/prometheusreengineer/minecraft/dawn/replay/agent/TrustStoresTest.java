package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Collections;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrustStoresTest {
    @TempDir
    Path dir;

    @Test
    void keepsTheJdkCasAndAddsTheReplayCa() throws Exception {
        Path pem = selfSignedCa(dir, "CN=Test CA");
        KeyStore jdk = KeyStore.getInstance(KeyStore.getDefaultType());
        try (InputStream in = Files.newInputStream(TrustStores.jdkCacerts())) {
            jdk.load(in, TrustStores.PASSWORD);
        }

        KeyStore merged = TrustStores.merge(TrustStores.jdkCacerts(), pem);
        assertEquals(jdk.size() + 1, merged.size());
        for (String alias : Collections.list(jdk.aliases())) {
            assertTrue(merged.containsAlias(alias), alias);
        }

        // Written and read back the way javax.net.ssl.trustStore is, it trusts the CA.
        Path file = dir.resolve("trust.p12");
        TrustStores.write(merged, file);
        KeyStore read = KeyStore.getInstance(merged.getType());
        try (InputStream in = Files.newInputStream(file)) {
            read.load(in, TrustStores.PASSWORD);
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(read);
        X509TrustManager trust = (X509TrustManager) factory.getTrustManagers()[0];
        X509Certificate ca = (X509Certificate) read.getCertificate(TrustStores.ALIAS);
        assertDoesNotThrow(() -> trust.checkServerTrusted(new X509Certificate[] {ca}, "ECDHE_ECDSA"));
    }

    /** A CA made with the build JDK's keytool, as a PEM file. */
    static Path selfSignedCa(Path dir, String name) throws Exception {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Path store = dir.resolve("ca.p12");
        Path pem = dir.resolve("ca.pem");
        run(keytool, "-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1", "-dname",
                name, "-ext", "bc:c", "-validity", "1", "-keystore", store.toString(), "-storepass", "changeit");
        run(keytool, "-exportcert", "-rfc", "-alias", "ca", "-keystore", store.toString(), "-storepass", "changeit",
                "-file", pem.toString());
        return pem;
    }

    private static void run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }
}
