package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Which host names go to the replay, and where: {@code prometheus.replay.hosts} (comma-separated) to
 * {@code prometheus.replay.address} (an IP literal, 127.0.0.1 by default).
 */
public record ReplayHosts(Set<String> hosts, InetAddress address) {
    public static final String HOSTS = "prometheus.replay.hosts";
    public static final String ADDRESS = "prometheus.replay.address";

    public static ReplayHosts fromSystemProperties() {
        return parse(System.getProperty(HOSTS, ""), System.getProperty(ADDRESS, "127.0.0.1"));
    }

    static ReplayHosts parse(String hosts, String address) {
        Set<String> names = Arrays.stream(hosts.split(","))
                .map(ReplayHosts::normalize)
                .filter(name -> !name.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        return new ReplayHosts(names, literal(address.trim()));
    }

    /** Whether {@code host} goes to the replay. Names compare case-insensitively, a trailing dot ignored. */
    public boolean matches(String host) {
        return hosts.contains(normalize(host));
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
