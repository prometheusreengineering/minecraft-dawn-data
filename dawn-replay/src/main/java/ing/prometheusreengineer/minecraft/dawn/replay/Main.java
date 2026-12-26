package ing.prometheusreengineer.minecraft.dawn.replay;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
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
 *   --exercise SECONDS change the loadout once, this long after Dawn has it, and put it back ({@link Exercise}), for
 *                      recordings nobody uses the wardrobe in (optional)
 * </pre>
 *
 * <p>{@code sanitize}: cuts a recording down to what can be published ({@link Sanitizer}), and refuses one that can't
 * be replayed ({@link Replayable}); nothing is written then.
 *
 * <pre>
 *   --in FILE          the raw recording (recording.jsonl)
 *   --out FILE         the published one (published.jsonl)
 * </pre>
 *
 * <p>{@code serve}: plays a recording back as api.dawn.gg ({@link ReplayBackend}).
 *
 * <pre>
 *   --recording FILE   the recording (published.jsonl)
 *   --ca, --bind, --port, --hosts   as for record
 *   --token FILE       where to write an access token for the recording's user, for DAWN_ACCESS_TOKEN (optional)
 *   --unanswered FILE  where to list the requests the recording couldn't answer, kept up to date (optional)
 *   --changes FILE     where to list the requests that change the account, which the patch answers itself (optional)
 *   --manifests DIR    Dawn's manifests for the versions not recorded, as DIR/&lt;minecraft&gt;-&lt;loader&gt;/manifest.json
 *                      (optional; the patch's CI passes the ones dawn_targets.py downloaded)
 * </pre>
 */
public final class Main {
    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main() {}

    private static final String USAGE = String.join("\n",
            "usage: dawn-replay record [--out FILE] [--ca FILE] [--bind ADDRESS] [--port PORT] [--hosts LIST]"
                    + " [--upstream URL] [--exercise SECONDS]",
            "       dawn-replay sanitize [--in FILE] [--out FILE]",
            "       dawn-replay serve [--recording FILE] [--ca FILE] [--bind ADDRESS] [--port PORT] [--hosts LIST]"
                    + " [--token FILE] [--unanswered FILE] [--changes FILE] [--manifests DIR]");

    public static void main(String[] args) throws Exception {
        String command = args.length == 0 ? "" : args[0];
        Map<String, String> options = options(Arrays.copyOfRange(args, Math.min(1, args.length), args.length));
        switch (command) {
            case "record" -> record(options);
            case "sanitize" -> sanitize(options);
            case "serve" -> serve(options);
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
        List<String> missing = Replayable.missing(published);
        if (!missing.isEmpty()) {
            log.error("{} can't be replayed; it has no {}", in, String.join(", no ", missing));
            System.exit(1);
        }
        published.write(out);
        log.info("Kept {} of {} lines of {} in {}", published.lines().size(), raw.lines().size(), in, out);
    }

    private static void serve(Map<String, String> options) throws Exception {
        Path file = Path.of(options.getOrDefault("recording", "published.jsonl"));
        Path ca = Path.of(options.getOrDefault("ca", "replay-ca/ca.pem"));
        InetAddress bind = InetAddress.getByName(options.getOrDefault("bind", "127.0.0.1"));
        int port = Integer.parseInt(options.getOrDefault("port", "443"));
        List<String> hosts = Arrays.asList(options.getOrDefault("hosts", "api.dawn.gg").split(","));

        Path manifests = options.containsKey("manifests") ? Path.of(options.get("manifests")) : null;
        if (manifests != null && !Files.isDirectory(manifests)) {
            throw new IllegalArgumentException("--manifests " + manifests + " isn't a folder");
        }
        ReplayBackend backend = new ReplayBackend(Recording.read(file), manifests);
        if (options.containsKey("token")) {
            write(Path.of(options.get("token")), backend.accessToken() + "\n");
        }
        if (options.containsKey("unanswered")) {
            Path unanswered = Path.of(options.get("unanswered"));
            write(unanswered, "");
            backend.onUnanswered(what -> {
                try {
                    write(unanswered, String.join("\n", backend.unanswered()) + "\n");
                } catch (IOException e) {
                    log.warn("writing {} failed: {}", unanswered, e.toString());
                }
            });
        }
        if (options.containsKey("changes")) {
            Path changes = Path.of(options.get("changes"));
            write(changes, "");
            backend.onChange(what -> {
                try {
                    Files.writeString(changes, what + "\n", StandardOpenOption.APPEND);
                } catch (IOException e) {
                    log.warn("writing {} failed: {}", changes, e.toString());
                }
            });
        }
        Pki pki = Pki.generate(hosts);
        TlsServer server = TlsServer.serve(new InetSocketAddress(bind, port), pki.serverContext(), backend);
        pki.writeCa(ca);
        log.info("Replaying {} as {} on {}:{} for user {}", file, hosts, bind.getHostAddress(), server.port(),
                backend.userId());
        log.info("Start the game with -javaagent:replay-agent.jar -Dprometheus.replay.hosts={}"
                        + " -Dprometheus.replay.address={} -Dprometheus.replay.ca={}",
                String.join(",", hosts), bind.getHostAddress(), ca.toAbsolutePath());

        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            List<String> unanswered = backend.unanswered();
            log.info("Stopped; {} unanswered{}", unanswered.size(),
                    unanswered.isEmpty() ? "" : ": " + String.join(", ", unanswered));
            stopped.countDown();
        }));
        stopped.await();
    }

    private static void write(Path file, String text) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, text, StandardCharsets.UTF_8);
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
        Upstream upstream = Upstream.of(upstreamUri);
        Exercise exercise = options.containsKey("exercise")
                ? new Exercise(upstream, recording, Duration.ofSeconds(Long.parseLong(options.get("exercise"))),
                        Exercise.PAUSE)
                : null;
        if (exercise != null) {
            exercise.done().whenComplete((result, error) -> {
                if (error != null) {
                    log.error("The loadout change failed: {}", error.toString());
                } else if (result.skipped() != null) {
                    log.error("No loadout change: {}", result.skipped());
                } else {
                    log.info("Changed the loadout and put it back");
                }
            });
        }
        TlsServer server = TlsServer.record(
                new InetSocketAddress(bind, port), pki.serverContext(), upstream, recording, exercise);
        pki.writeCa(ca);
        log.info("Recording {} as {} on {}:{} to {}", upstreamUri, hosts, bind.getHostAddress(), server.port(), out);
        log.info("Start the game with -javaagent:replay-agent.jar -Dprometheus.replay.hosts={}"
                        + " -Dprometheus.replay.address={} -Dprometheus.replay.ca={}",
                String.join(",", hosts), bind.getHostAddress(), ca.toAbsolutePath());

        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            if (exercise != null) {
                exercise.close();
            }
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
