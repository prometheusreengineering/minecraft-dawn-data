package ing.prometheusreengineer.minecraft.dawn.replay;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code java -jar dawn-replay.jar <command> [options]}.
 *
 * <p>{@code record}: records a session against Dawn's real backend.
 *
 * <pre>
 *   --out FILE         the recording (recording.jsonl)
 *   --ca FILE          where to write the run's CA certificate, for the agent (replay-ca/ca.pem); written once the
 *                      server listens, so its presence means ready
 *   --bind ADDRESS     the address to listen on (127.0.0.1); the agent's prometheus.replay.address
 *   --port PORT        the port (443, the only one Dawn's websocket connects to)
 *   --hosts LIST       the names the certificate is for (api.dawn.gg); the agent's prometheus.replay.hosts
 *   --upstream URL     the real backend (https://api.dawn.gg)
 * </pre>
 *
 * <p>{@code sanitize}: cuts a recording down to what can be published ({@link Sanitizer}).
 *
 * <pre>
 *   --in FILE          the raw recording (recording.jsonl)
 *   --out FILE         the published one (published.jsonl)
 * </pre>
 */
public final class Main {
    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main() {}

    private static final String USAGE = String.join("\n",
            "usage: dawn-replay record [--out FILE] [--ca FILE] [--bind ADDRESS] [--port PORT] [--hosts LIST]"
                    + " [--upstream URL]",
            "       dawn-replay sanitize [--in FILE] [--out FILE]");

    public static void main(String[] args) throws Exception {
        String command = args.length == 0 ? "" : args[0];
        Map<String, String> options = options(Arrays.copyOfRange(args, Math.min(1, args.length), args.length));
        switch (command) {
            case "record" -> record(options);
            case "sanitize" -> sanitize(options);
            default -> {
                System.err.println(USAGE);
                System.exit(2);
            }
        }
    }

    private static void sanitize(Map<String, String> options) throws Exception {
        Path in = Path.of(options.getOrDefault("in", "recording.jsonl"));
        Path out = Path.of(options.getOrDefault("out", "published.jsonl"));
        Recording raw = Recording.read(in);
        Recording published = Sanitizer.sanitize(raw);
        published.write(out);
        log.info("Kept {} of {} lines of {} in {}", published.lines().size(), raw.lines().size(), in, out);
    }

    private static void record(Map<String, String> options) throws Exception {
        Path out = Path.of(options.getOrDefault("out", "recording.jsonl"));
        Path ca = Path.of(options.getOrDefault("ca", "replay-ca/ca.pem"));
        InetAddress bind = InetAddress.getByName(options.getOrDefault("bind", "127.0.0.1"));
        int port = Integer.parseInt(options.getOrDefault("port", "443"));
        List<String> hosts = Arrays.asList(options.getOrDefault("hosts", "api.dawn.gg").split(","));
        URI upstreamUri = URI.create(options.getOrDefault("upstream", "https://api.dawn.gg"));

        Pki pki = Pki.generate(hosts);
        RecordingWriter recording = new RecordingWriter(out, upstreamUri.toString());
        TlsServer server = TlsServer.record(
                new InetSocketAddress(bind, port), pki.serverContext(), Upstream.of(upstreamUri), recording);
        pki.writeCa(ca);
        log.info("Recording {} as {} on {}:{} to {}", upstreamUri, hosts, bind.getHostAddress(), server.port(), out);
        log.info("Start the game with -javaagent:replay-agent.jar -Dprometheus.replay.hosts={}"
                        + " -Dprometheus.replay.address={} -Dprometheus.replay.ca={}",
                String.join(",", hosts), bind.getHostAddress(), ca.toAbsolutePath());

        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            try {
                recording.close();
            } catch (Exception e) {
                log.warn("closing the recording failed", e);
            }
            log.info("Stopped; the recording is {}", out);
            stopped.countDown();
        }));
        stopped.await();
    }

    static Map<String, String> options(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("expected --name value, got " + args[i]);
            }
            options.put(args[i].substring(2), args[++i]);
        }
        return options;
    }
}
