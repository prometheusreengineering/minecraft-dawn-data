package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ResolverTest {
    private final List<String> builtinLookups = new ArrayList<>();
    private final InetAddressResolver builtin = new InetAddressResolver() {
        @Override
        public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
            builtinLookups.add(host);
            return Stream.of(InetAddress.getByAddress(host, new byte[] {1, 2, 3, 4}));
        }

        @Override
        public String lookupByAddress(byte[] address) {
            return "builtin";
        }
    };
    private final InetAddressResolver resolver =
            new ReplayResolverProvider.Resolver(ReplayHosts.parse("api.dawn.gg", "127.0.0.1"), builtin);
    private final InetAddressResolver.LookupPolicy any =
            InetAddressResolver.LookupPolicy.of(InetAddressResolver.LookupPolicy.IPV4);

    @Test
    void replayHostGoesToTheReplayAddress() throws UnknownHostException {
        InetAddress address = resolver.lookupByName("api.dawn.gg", any).findFirst().orElseThrow();
        assertArrayEquals(new byte[] {127, 0, 0, 1}, address.getAddress());
        // TLS checks the certificate against the name asked for, so it must survive.
        assertEquals("api.dawn.gg", address.getHostName());
        assertEquals(List.of(), builtinLookups);
    }

    @Test
    void otherHostsGoToTheJdk() throws UnknownHostException {
        InetAddress address = resolver.lookupByName("cdn.dawn.gg", any).findFirst().orElseThrow();
        assertArrayEquals(new byte[] {1, 2, 3, 4}, address.getAddress());
        assertEquals(List.of("cdn.dawn.gg"), builtinLookups);
        assertEquals("builtin", resolver.lookupByAddress(new byte[] {127, 0, 0, 1}));
    }
}
