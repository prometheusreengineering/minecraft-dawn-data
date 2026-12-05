package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Changes the account's loadout once during a recording, so it holds the equip flow without anyone using the wardrobe
 * (the scheduled recording runs with nobody at the game): a {@code PUT /v2/cosmetics/equipped}, the backend's
 * {@code cosmetics.loadout.changed} push, and Dawn fetching the loadout again.
 *
 * <p>It waits until Dawn has fetched the loadout and subscribed to {@code cosmetics.loadout}, then {@link #settle} more,
 * equips an owned cosmetic (or unequips everything, when the account owns nothing that isn't worn), and after
 * {@link #pause} puts the loadout back as it was. The requests are sent to the real backend with the headers Dawn sent
 * for its own loadout fetch, never written down, and recorded as Dawn's are, marked {@code exercise}.
 */
final class Exercise implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Exercise.class);

    static final String EQUIPPED = "/v2/cosmetics/equipped";
    static final String LOADOUT_CHANNEL = "cosmetics.loadout";
    static final String LOADOUT_CHANGED = "cosmetics.loadout.changed";
    private static final Duration EVENT_TIMEOUT = Duration.ofSeconds(15);
    /** How long the changed loadout stays on before it's put back: long enough for Dawn to fetch it again. */
    static final Duration PAUSE = Duration.ofSeconds(5);

    private final Upstream upstream;
    private final RecordingWriter recording;
    private final Duration settle;
    private final Duration pause;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "exercise");
        thread.setDaemon(true);
        return thread;
    });
    private final CompletableFuture<Result> done = new CompletableFuture<>();

    // What Dawn has fetched so far; guarded by this.
    private final Map<String, String> types = new HashMap<>();
    private final TreeSet<String> owned = new TreeSet<>();
    private JsonObject slots;
    private List<Map.Entry<String, String>> headers;
    private boolean subscribed;
    private boolean started;
    private CompletableFuture<Void> changed = new CompletableFuture<>();

    /** What happened: the loadout it equipped and the one it put back, or why it did nothing. */
    record Result(JsonObject changedTo, JsonObject restored, String skipped) {}

    Exercise(Upstream upstream, RecordingWriter recording, Duration settle, Duration pause) {
        this.upstream = upstream;
        this.recording = recording;
        this.settle = settle;
        this.pause = pause;
    }

    CompletableFuture<Result> done() {
        return done;
    }

    /** Dawn's request, before it's sent on. */
    synchronized void onRequest(String method, String path, Iterable<Map.Entry<String, String>> requestHeaders) {
        if (!"GET".equals(method) || !EQUIPPED.equals(Recording.bare(path))) {
            return;
        }
        List<Map.Entry<String, String>> kept = new ArrayList<>();
        for (Map.Entry<String, String> header : requestHeaders) {
            String name = header.getKey().toLowerCase(Locale.ROOT);
            if (Upstream.forwards(name, false) && !name.equals("content-type")) {
                kept.add(Map.entry(header.getKey(), header.getValue()));
            }
        }
        headers = kept;
        maybeStart();
    }

    /** The backend's answer to one of Dawn's requests, as recorded. */
    synchronized void onResponse(String method, String path, int status, JsonElement body) {
        if (!"GET".equals(method) || status != 200 || body == null || !body.isJsonObject()) {
            return;
        }
        JsonObject object = body.getAsJsonObject();
        switch (Recording.bare(path)) {
            case "/v2/cosmetics/catalog" -> {
                if (object.has("items") && object.get("items").isJsonArray()) {
                    for (JsonElement item : object.getAsJsonArray("items")) {
                        String id = value(item.getAsJsonObject(), "id");
                        String type = string(item.getAsJsonObject(), "type");
                        if (id != null && type != null) {
                            types.put(id, type);
                        }
                    }
                }
            }
            case "/v2/cosmetics/owned" -> {
                if (object.has("ownerships") && object.get("ownerships").isJsonArray()) {
                    for (JsonElement ownership : object.getAsJsonArray("ownerships")) {
                        String id = value(ownership.getAsJsonObject(), "cosmeticId");
                        if (id != null) {
                            owned.add(id);
                        }
                    }
                }
            }
            case EQUIPPED -> {
                JsonObject equipped = object.has("equipped") && object.get("equipped").isJsonObject()
                        ? object.getAsJsonObject("equipped")
                        : null;
                if (equipped != null && equipped.has("slots") && equipped.get("slots").isJsonObject()) {
                    slots = equipped.getAsJsonObject("slots").deepCopy();
                    maybeStart();
                }
            }
            default -> {}
        }
    }

    /** A websocket message from the backend to Dawn. */
    synchronized void onServerMessage(JsonElement message) {
        if (message == null || !message.isJsonObject()) {
            return;
        }
        JsonObject object = message.getAsJsonObject();
        String type = string(object, "type");
        if ("subscribed".equals(type) && LOADOUT_CHANNEL.equals(string(object, "channel"))) {
            subscribed = true;
            maybeStart();
        } else if ("event".equals(type) && LOADOUT_CHANGED.equals(string(object, "event_type"))) {
            changed.complete(null);
        }
    }

    private void maybeStart() {
        if (started || headers == null || slots == null || !subscribed) {
            return;
        }
        started = true;
        log.info("Dawn has its loadout; changing it in {}s", settle.toSeconds());
        executor.schedule(this::run, settle.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void run() {
        try {
            JsonObject original;
            Optional<JsonObject> change;
            synchronized (this) {
                original = slots.deepCopy();
                change = change(original, owned, types);
            }
            if (change.isEmpty()) {
                log.warn("The account owns no cosmetic it could equip and wears none; the loadout stays as it is");
                done.complete(new Result(null, null, "the account owns no cosmetic it could equip and wears none"));
                return;
            }
            put(change.get());
            Thread.sleep(pause.toMillis());
            put(original);
            done.complete(new Result(change.get(), original, null));
        } catch (Exception e) {
            log.warn("Changing the loadout failed: {}", e.toString());
            done.completeExceptionally(e);
        }
    }

    /**
     * The loadout to change to: {@code slots} with the first owned cosmetic (by id) that has a slot type and isn't
     * worn, or with nothing when there's none and something is worn; empty when neither.
     */
    static Optional<JsonObject> change(JsonObject slots, Collection<String> owned, Map<String, String> types) {
        TreeSet<String> worn = new TreeSet<>();
        for (Map.Entry<String, JsonElement> slot : slots.entrySet()) {
            if (slot.getValue().isJsonObject()) {
                String id = string(slot.getValue().getAsJsonObject(), "value");
                if (id != null) {
                    worn.add(id);
                }
            }
        }
        for (String id : new TreeSet<>(owned)) {
            String type = types.get(id);
            // Emotes go on the emote wheel, not in a slot.
            if (type == null || !type.startsWith("COSMETIC_TYPE_") || type.contains("EMOTE") || worn.contains(id)) {
                continue;
            }
            JsonObject changed = slots.deepCopy();
            JsonObject value = new JsonObject();
            value.addProperty("value", id);
            changed.add(type, value);
            return Optional.of(changed);
        }
        return slots.size() == 0 ? Optional.empty() : Optional.of(new JsonObject());
    }

    private void put(JsonObject newSlots) throws Exception {
        JsonObject request = new JsonObject();
        request.add("slots", newSlots);
        byte[] body = Recording.GSON.toJson(request).getBytes(StandardCharsets.UTF_8);
        HttpRequest.Builder builder = HttpRequest.newBuilder(upstream.restUri(EQUIPPED))
                .timeout(Upstream.TIMEOUT)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                .header("Content-Type", "application/json");
        CompletableFuture<Void> event;
        synchronized (this) {
            headers.forEach(header -> builder.header(header.getKey(), header.getValue()));
            changed = new CompletableFuture<>();
            event = changed;
        }
        HttpResponse<byte[]> response = upstream.http().send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());

        JsonObject line = RecordingWriter.line("http");
        line.addProperty("method", "PUT");
        line.addProperty("path", EQUIPPED);
        line.addProperty("exercise", true);
        Bodies.put(line, "request", body, null);
        line.addProperty("status", response.statusCode());
        line.addProperty("contentType", response.headers().firstValue("content-type").orElse(null));
        Bodies.put(line, "body", response.body(), response.headers().firstValue("content-encoding").orElse(null));
        recording.write(line);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("the backend answered the loadout change with " + response.statusCode());
        }
        log.info("PUT {} -> 200 ({} slots)", EQUIPPED, newSlots.size());
        try {
            event.get(EVENT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IllegalStateException("no " + LOADOUT_CHANGED + " push within " + EVENT_TIMEOUT.toSeconds() + "s");
        }
    }

    private static String value(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonObject() ? string(object.getAsJsonObject(key), "value") : null;
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
