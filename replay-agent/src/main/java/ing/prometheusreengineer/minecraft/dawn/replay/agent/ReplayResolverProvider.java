package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.stream.Stream;

/**
 * Resolves the replay's hosts to its address, and every other name through the JDK. Netty (Dawn's websocket) and
 * HttpURLConnection (Dawn's REST calls and the patch's proxy) both look names up through {@link InetAddress}, so this
 * redirects them without touching Dawn's classes. The JDK loads it with the system class loader on the first lookup,
 * which sees it because a {@code -javaagent} jar is on the system class path.
 *
 * <p>The JDK has this provider interface from Java 18, so this class alone is compiled for 18; older JDKs never load it,
 * and {@link NameServices} redirects them instead.
 */
public final class ReplayResolverProvider extends InetAddressResolverProvider {
    @Override
    public InetAddressResolver get(Configuration configuration) {
        ReplayHosts replay = ReplayHosts.fromSystemProperties();
        if (!replay.hosts().isEmpty()) {
            System.err.println(
                    "[prometheus-replay] " + replay.hosts() + " resolve to " + replay.address().getHostAddress());
        }
        return new Resolver(replay, configuration.builtinResolver());
    }

    @Override
    public String name() {
        return "prometheus-replay";
    }

    record Resolver(ReplayHosts replay, InetAddressResolver builtin) implements InetAddressResolver {
        @Override
        public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
            if (replay.matches(host)) {
                return Stream.of(replay.resolve(host));
            }
            return builtin.lookupByName(host, policy);
        }

        @Override
        public String lookupByAddress(byte[] address) throws UnknownHostException {
            return builtin.lookupByAddress(address);
        }
    }
}
