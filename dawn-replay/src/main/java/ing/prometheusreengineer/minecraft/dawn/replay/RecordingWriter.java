package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/**
 * Writes a recording: JSON lines, the first a header, each later one stamped with {@code t}, the milliseconds since the
 * recording started. Lines are flushed as they're written, so a killed recorder still leaves a usable file.
 *
 * <p>Line types (the contract with serve mode). Bodies and messages are JSON under their name, or {@code <name>Text}
 * or {@code <name>Base64} when they aren't ({@link Bodies}).
 *
 * <ul>
 *   <li>{@code recording}: {@code version}, {@code recordedAt}, {@code upstream}; {@code sanitized} once
 *       {@link Sanitizer} has cut it down for publishing.
 *   <li>{@code http}: {@code method}, {@code path}, {@code request} (the body sent), {@code status},
 *       {@code contentType}, {@code body}; {@code redacted} instead of bodies for login calls; {@code error} instead
 *       of the answer when the backend couldn't be reached.
 *   <li>{@code ws-open}: {@code conn} (numbers connections), {@code path}, {@code status} (101, or the backend's
 *       refusal).
 *   <li>{@code ws}: {@code conn}, {@code from} ({@code client} or {@code server}), {@code message}.
 *   <li>{@code ws-close}: {@code conn}, {@code by} ({@code client}, {@code server} or {@code error}), {@code code},
 *       {@code reason}.
 * </ul>
 */
final class RecordingWriter implements Closeable {
    static final int VERSION = 1;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    private final BufferedWriter out;
    private final long start = System.nanoTime();

    RecordingWriter(Path file, String upstream) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        out = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
        JsonObject header = new JsonObject();
        header.addProperty("type", "recording");
        header.addProperty("version", VERSION);
        header.addProperty("recordedAt", Instant.now().toString());
        header.addProperty("upstream", upstream);
        writeLine(header);
    }

    static JsonObject line(String type) {
        JsonObject line = new JsonObject();
        line.addProperty("type", type);
        return line;
    }

    void write(JsonObject line) {
        line.addProperty("t", (System.nanoTime() - start) / 1_000_000);
        writeLine(line);
    }

    private synchronized void writeLine(JsonObject line) {
        try {
            out.write(GSON.toJson(line));
            out.newLine();
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        out.close();
    }
}
