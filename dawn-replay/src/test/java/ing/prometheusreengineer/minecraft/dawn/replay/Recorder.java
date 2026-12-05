package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;

/** A test backend with a recorder in front of it, on a free loopback port. */
final class Recorder implements AutoCloseable {
    final TestBackend backend;
    final Pki pki;
    final Path file;
    final Exercise exercise;
    private final RecordingWriter writer;
    private final TlsServer server;

    Recorder(Path dir) throws Exception {
        this(dir, false);
    }

    /** With {@code exercise}, the recorder changes the loadout as soon as Dawn has it. */
    Recorder(Path dir, boolean exercise) throws Exception {
        backend = new TestBackend();
        pki = Pki.generate(List.of(DawnLikeClient.HOST));
        file = dir.resolve("recording.jsonl");
        writer = new RecordingWriter(file, backend.restBase().toString());
        Upstream upstream = Upstream.of(backend.restBase(), backend.wsBase());
        this.exercise = exercise ? new Exercise(upstream, writer, Duration.ZERO, Duration.ofMillis(100)) : null;
        server = TlsServer.record(new InetSocketAddress("127.0.0.1", 0), pki.serverContext(), upstream, writer,
                this.exercise);
    }

    int port() {
        return server.port();
    }

    String text() throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    List<JsonObject> lines() throws IOException {
        return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .map(line -> JsonParser.parseString(line).getAsJsonObject())
                .toList();
    }

    /** The first line matching, waiting for it a while: lines are written as the relay happens. */
    JsonObject await(Predicate<JsonObject> wanted) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            for (JsonObject line : lines()) {
                if (wanted.test(line)) {
                    return line;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no such line in\n" + text());
    }

    static Predicate<JsonObject> type(String type) {
        return line -> type.equals(line.get("type").getAsString());
    }

    @Override
    public void close() throws Exception {
        server.close();
        if (exercise != null) {
            exercise.close();
        }
        writer.close();
        backend.close();
    }
}
