package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Which host names go to the replay, and where: {@code prometheus.replay.hosts} (comma-separated) to
 * {@code prometheus.replay.address} (an IP literal, 127.0.0.1 by default). Java 8, like the rest of the agent but
 * {@link ReplayResolverProvider}, since Dawn's oldest builds run on it.
 */
public final class ReplayHosts {
    public static final String HOSTS = "prometheus.replay.hosts";
    public static final String ADDRESS = "prometheus.replay.address";

    private final Set<String> hosts;
    private final InetAddress address;

    private ReplayHosts(Set<String> hosts, InetAddress address) {
        this.hosts = hosts;
        this.address = address;
    }

    public static ReplayHosts fromSystemProperties() {
        return parse(System.getProperty(HOSTS, ""), System.getProperty(ADDRESS, "127.0.0.1"));
    }

    static ReplayHosts parse(String hosts, String address) {
        Set<String> names = new LinkedHashSet<>();
        for (String host : hosts.split(",")) {
            String name = normalize(host);
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return new ReplayHosts(Collections.unmodifiableSet(names), literal(address.trim()));
    }

    public Set<String> hosts() {
        return hosts;
    }

    public InetAddress address() {
        return address;
    }

    /** Whether {@code host} goes to the replay. Names compare case-insensitively, a trailing dot ignored. */
    public boolean matches(String host) {
        return hosts.contains(normalize(host));
    }

    /** The replay's address under the name asked for: TLS checks the certificate against that name. */
    public InetAddress resolve(String host) throws UnknownHostException {
        return InetAddress.getByAddress(host, address.getAddress());
    }

    private static String normalize(String host) {
        String name = host.trim().toLowerCase(Locale.ROOT);
        return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    }

    // Parsing an IP literal never does a lookup, which matters: this runs inside the resolver.
    private static InetAddress literal(String address) {
        if (!address.matches("[0-9.]+|[0-9a-fA-F:]+")) {
            throw new IllegalArgumentException(ADDRESS + " must be an IP address, not " + address);
        }
        try {
            return InetAddress.getByName(address);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(ADDRESS + " must be an IP address, not " + address, e);
        }
    }
}
