package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/** A test backend with a recorder in front of it, on a free loopback port. */
final class Recorder implements AutoCloseable {
    final TestBackend backend;
    final Pki pki;
    final Path file;
    private final RecordingWriter writer;
    private final RecordServer server;

    Recorder(Path dir) throws Exception {
        backend = new TestBackend();
        pki = Pki.generate(List.of(DawnLikeClient.HOST));
        file = dir.resolve("recording.jsonl");
        writer = new RecordingWriter(file, backend.restBase().toString());
        server = RecordServer.start(new InetSocketAddress("127.0.0.1", 0), pki.serverContext(),
                Upstream.of(backend.restBase(), backend.wsBase()), writer);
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
        writer.close();
        backend.close();
    }
}
