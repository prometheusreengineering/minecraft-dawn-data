package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;

/**
 * Makes the game trust the replay's CA in addition to the JDK's, through {@code javax.net.ssl.trustStore}: Dawn's
 * websocket builds its SslContext with the default TrustManagerFactory, which reads that property when it's created, so
 * this must be set before the game starts. The CA is the agent argument or {@code prometheus.replay.ca} (a PEM file
 * that dawn-replay writes); without one, only the resolver ({@link ReplayResolverProvider}) acts.
 */
public final class ReplayAgent {
    public static final String CA = "prometheus.replay.ca";

    private ReplayAgent() {}

    public static void premain(String args, Instrumentation instrumentation) throws Exception {
        String ca = args != null && !args.isBlank() ? args : System.getProperty(CA);
        if (ca == null || ca.isBlank()) {
            System.err.println("[prometheus-replay] no CA given (" + CA + "); trusting the JDK's CAs only");
            return;
        }
        if (System.getProperty("javax.net.ssl.trustStore") != null) {
            // Merging into another store would need its password; nothing we run sets one.
            throw new IllegalStateException("javax.net.ssl.trustStore is already set");
        }
        KeyStore store = TrustStores.merge(TrustStores.jdkCacerts(), Path.of(ca));
        Path file = Files.createTempFile("prometheus-replay-trust", ".p12");
        file.toFile().deleteOnExit();
        TrustStores.write(store, file);
        System.setProperty("javax.net.ssl.trustStore", file.toString());
        System.setProperty("javax.net.ssl.trustStorePassword", new String(TrustStores.PASSWORD));
        System.setProperty("javax.net.ssl.trustStoreType", store.getType());
        System.err.println("[prometheus-replay] trusting " + ca + " in addition to the JDK's CAs");
    }
}
