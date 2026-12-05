package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** A recording read back: its header and its lines, in the format {@link RecordingWriter} documents. */
record Recording(JsonObject header, List<JsonObject> lines) {
    static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    static Recording read(Path file) throws IOException {
        List<JsonObject> all = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) {
                all.add(JsonParser.parseString(line).getAsJsonObject());
            }
        }
        if (all.isEmpty() || !"recording".equals(type(all.get(0)))) {
            throw new IOException(file + " isn't a recording: it doesn't start with a recording line");
        }
        JsonObject header = all.get(0);
        int version = header.get("version").getAsInt();
        if (version != RecordingWriter.VERSION) {
            throw new IOException(file + " is a version " + version + " recording; this reads version "
                    + RecordingWriter.VERSION);
        }
        return new Recording(header, List.copyOf(all.subList(1, all.size())));
    }

    void write(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        StringBuilder out = new StringBuilder(GSON.toJson(header)).append('\n');
        for (JsonObject line : lines) {
            out.append(GSON.toJson(line)).append('\n');
        }
        Files.writeString(file, out, StandardCharsets.UTF_8);
    }

    static String type(JsonObject line) {
        return line.has("type") ? line.get("type").getAsString() : "";
    }

    /** An http line's path without its query. */
    static String bare(String path) {
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }
}
