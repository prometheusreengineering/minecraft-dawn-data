package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import java.lang.instrument.Instrumentation;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;

/**
 * Makes the game trust the replay's CA in addition to the JDK's, through {@code javax.net.ssl.trustStore}: Dawn's
 * websocket builds its SslContext with the default TrustManagerFactory, which reads that property when it's created, so
 * this must be set before the game starts. The CA is the agent argument or {@code prometheus.replay.ca} (a PEM file
 * that dawn-replay writes); without one, only the resolver ({@link ReplayResolverProvider}) acts.
 *
 * <p>The JDK picks its resolver once, on the first lookup, through the thread's context class loader. In the game that
 * is often a mod loader's (Fabric's Knot), which can't load the agent's classes and fails the lookup, so the agent
 * makes the first lookup itself, while the context class loader is still the system one.
 */
public final class ReplayAgent {
    public static final String CA = "prometheus.replay.ca";

    private ReplayAgent() {}

    public static void premain(String args, Instrumentation instrumentation) throws Exception {
        installResolver();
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

    /** Makes the JDK pick its resolver now, and checks it's ours: a replay host must resolve to the replay. */
    static void installResolver() throws UnknownHostException {
        ReplayHosts replay = ReplayHosts.fromSystemProperties();
        if (replay.hosts().isEmpty()) {
            InetAddress.getByName("localhost");
            return;
        }
        String host = replay.hosts().iterator().next();
        InetAddress resolved = InetAddress.getByName(host);
        if (!resolved.equals(replay.address())) {
            throw new IllegalStateException(host + " resolved to " + resolved.getHostAddress() + ", not the replay ("
                    + replay.address().getHostAddress() + "): another resolver is installed");
        }
    }
}
