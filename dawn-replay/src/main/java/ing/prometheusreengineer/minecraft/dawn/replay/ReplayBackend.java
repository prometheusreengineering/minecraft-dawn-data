package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dawn's backend, played back from a recording: REST calls are answered with what was recorded for the same method and
 * path (with its query, else without), the first answer recorded. On top of that it keeps what a session changes:
 *
 * <ul>
 *   <li>The equipped loadout: {@code PUT cosmetics/equipped} replaces its slots and bumps its revision, the next
 *       {@code GET} returns it, and every websocket subscribed to {@code cosmetics.loadout} is told, as the real
 *       backend does, so Dawn fetches it again.
 *   <li>Login: {@code minecraft/server-id}, {@code has-joined} and {@code auth/refresh} are never recorded, so they're
 *       answered with an unsigned test JWT for the recording's user. Dawn only reads the token's subject.
 * </ul>
 *
 * <p>The websocket's welcome and its answers to subscriptions come from the recording too; a channel it never saw is
 * simply subscribed. What can't be answered is listed in {@link #unanswered()}. Thread-safe.
 *
 * <p>Dawn Loader asks for its Minecraft version's manifest before it loads Dawn, and a recording holds only the version
 * it was recorded on. Given a manifests folder, the others come from {@code <folder>/<minecraft>-<loader>/manifest.json}:
 * the manifests are public, the same for everyone, and the patch's CI downloads each one from Dawn
 * ({@code dawn_targets.py plan}). The recorded one still wins for its own version.
 */
final class ReplayBackend {
    private static final Logger log = LoggerFactory.getLogger(ReplayBackend.class);

    static final String JSON = "application/json";
    static final String LOADOUT_CHANNEL = "cosmetics.loadout";
    static final Duration TOKEN_LIFETIME = Duration.ofMinutes(15);
    static final String REFRESH_TOKEN = "prometheus-replay-refresh";
    private static final Pattern MANIFEST =
            Pattern.compile("/v2/deployments/game/stable/([0-9][0-9.]*-[a-z]+)/manifest\\.json");

    record Reply(int status, String contentType, byte[] body) {
        static Reply json(int status, JsonElement body) {
            return new Reply(status, JSON, Recording.GSON.toJson(body).getBytes(StandardCharsets.UTF_8));
        }
    }

    /** A websocket: the channels it subscribed to, and how to send it a message. */
    interface Session {
        Set<String> channels();

        void send(JsonObject message);
    }

    private final String userId;
    private final String userName;
    private final Map<String, JsonObject> byPath = new HashMap<>();
    private final Map<String, JsonObject> byBarePath = new HashMap<>();
    private final JsonObject welcome;
    private final Map<String, JsonObject> subscribeReplies = new HashMap<>();
    private final JsonObject loadoutEvent;
    private final List<Session> sessions = new CopyOnWriteArrayList<>();
    private final Set<String> unanswered = new LinkedHashSet<>();
    private final List<Consumer<String>> unansweredListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<String>> changes = new CopyOnWriteArrayList<>();
    private final SecureRandom random = new SecureRandom();
    private final Path manifests;

    private JsonObject equipped;
    private long revision;
    private boolean revisionIsString = true;

    ReplayBackend(Recording recording) {
        this(recording, null);
    }

    /** With {@code manifests}, a folder of Dawn's public manifests for the versions not recorded, or null. */
    ReplayBackend(Recording recording, Path manifests) {
        this.manifests = manifests;
        Sanitizer.Identity identity = Sanitizer.Identity.of(recording);
        userId = identity.userId();
        userName = identity.names().stream().findFirst().orElse(Sanitizer.USER_NAME);

        JsonObject welcome = null;
        JsonObject loadoutEvent = null;
        for (JsonObject line : recording.lines()) {
            switch (Recording.type(line)) {
                case "http" -> {
                    if (!line.has("status")) {
                        continue;
                    }
                    String method = line.get("method").getAsString();
                    String path = line.get("path").getAsString();
                    byPath.putIfAbsent(method + " " + path, line);
                    byBarePath.putIfAbsent(method + " " + Recording.bare(path), line);
                    if (equipped == null && "GET".equals(method)
                            && "/v2/cosmetics/equipped".equals(Recording.bare(path))
                            && line.has("body") && line.get("body").isJsonObject()
                            && line.getAsJsonObject("body").has("equipped")) {
                        equipped = line.getAsJsonObject("body").getAsJsonObject("equipped").deepCopy();
                    }
                }
                case "ws" -> {
                    if (!line.has("message") || !line.get("message").isJsonObject()
                            || !"server".equals(line.get("from").getAsString())) {
                        continue;
                    }
                    JsonObject message = line.getAsJsonObject("message");
                    String type = string(message, "type");
                    String channel = string(message, "channel");
                    if ("welcome".equals(type) && welcome == null) {
                        welcome = message.deepCopy();
                    } else if (("subscribed".equals(type) || "error".equals(type)) && !channel.isEmpty()) {
                        subscribeReplies.putIfAbsent(channel, message.deepCopy());
                    } else if ("event".equals(type) && LOADOUT_CHANNEL.equals(channel) && loadoutEvent == null) {
                        loadoutEvent = message.deepCopy();
                    }
                }
                default -> {}
            }
        }
        this.welcome = welcome != null ? welcome : defaultWelcome();
        this.loadoutEvent = loadoutEvent != null ? loadoutEvent : defaultLoadoutEvent();
        if (equipped == null) {
            equipped = defaultEquipped();
        }
        JsonElement recorded = equipped.get("loadoutRevision");
        revisionIsString = recorded == null || !recorded.isJsonPrimitive() || recorded.getAsJsonPrimitive().isString();
        revision = recorded == null ? 1 : Long.parseLong(recorded.getAsString());
    }

    String userId() {
        return userId;
    }

    /** An access token for the recording's user, as {@code has-joined} gives it: DAWN_ACCESS_TOKEN for a replayed game. */
    String accessToken() {
        return Tokens.jwt(userId, TOKEN_LIFETIME);
    }

    /** Told of each request that changes the account: with the patch, none may get here. */
    void onChange(Consumer<String> listener) {
        changes.add(listener);
    }

    // REST

    Reply http(String method, String path, byte[] request) {
        String bare = Recording.bare(path);
        if (bare.endsWith("/minecraft/server-id")) {
            JsonObject body = new JsonObject();
            byte[] serverId = new byte[20];
            random.nextBytes(serverId);
            body.addProperty("token", HexFormat.of().formatHex(serverId));
            return Reply.json(200, body);
        }
        if (bare.contains("/minecraft/has-joined/")) {
            JsonObject body = new JsonObject();
            body.addProperty("token", accessToken());
            body.addProperty("refreshToken", REFRESH_TOKEN);
            body.addProperty("expiresIn", TOKEN_LIFETIME.toSeconds());
            return Reply.json(200, body);
        }
        if (bare.endsWith("/auth/refresh")) {
            JsonObject body = new JsonObject();
            body.addProperty("accessToken", accessToken());
            body.addProperty("refreshToken", REFRESH_TOKEN);
            body.addProperty("expiresIn", TOKEN_LIFETIME.toSeconds());
            JsonObject id = new JsonObject();
            id.addProperty("value", userId);
            body.add("userId", id);
            body.addProperty("displayName", userName);
            return Reply.json(200, body);
        }
        if (bare.equals("/v2/cosmetics/equipped")) {
            if (method.equals("GET")) {
                return Reply.json(200, wrapEquipped());
            }
            if (method.equals("PUT")) {
                changes.forEach(listener -> listener.accept(method + " " + bare));
                return equip(request);
            }
        }
        JsonObject line = byPath.get(method + " " + path);
        if (line == null) {
            line = byBarePath.get(method + " " + bare);
        }
        if (line == null && method.equals("GET")) {
            Reply manifest = manifest(bare);
            if (manifest != null) {
                return manifest;
            }
        }
        if (line == null) {
            noteUnanswered(method + " " + bare);
            JsonObject body = new JsonObject();
            body.addProperty("code", "NOT_FOUND");
            body.addProperty("message", "not in the replayed recording");
            return Reply.json(404, body);
        }
        return recorded(line);
    }

    /** The manifest for {@code path} from the manifests folder, or null when it isn't one or the folder lacks it. */
    private Reply manifest(String path) {
        Matcher matcher = MANIFEST.matcher(path);
        if (manifests == null || !matcher.matches()) {
            return null;
        }
        Path file = manifests.resolve(matcher.group(1)).resolve("manifest.json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return new Reply(200, JSON, Files.readAllBytes(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Reply recorded(JsonObject line) {
        int status = line.get("status").getAsInt();
        String contentType = line.has("contentType") && !line.get("contentType").isJsonNull()
                ? line.get("contentType").getAsString()
                : null;
        byte[] body;
        if (line.has("body")) {
            body = Recording.GSON.toJson(line.get("body")).getBytes(StandardCharsets.UTF_8);
        } else if (line.has("bodyText")) {
            body = line.get("bodyText").getAsString().getBytes(StandardCharsets.UTF_8);
        } else if (line.has("bodyBase64")) {
            body = Base64.getDecoder().decode(line.get("bodyBase64").getAsString());
        } else {
            body = new byte[0];
        }
        return new Reply(status, contentType, body);
    }

    private Reply equip(byte[] request) {
        JsonObject slots;
        try {
            JsonElement parsed = JsonParser.parseString(new String(request, StandardCharsets.UTF_8));
            slots = parsed.isJsonObject() && parsed.getAsJsonObject().has("slots")
                    ? parsed.getAsJsonObject().getAsJsonObject("slots")
                    : null;
        } catch (JsonParseException | ClassCastException e) {
            slots = null;
        }
        if (slots == null) {
            JsonObject body = new JsonObject();
            body.addProperty("code", "INVALID_ARGUMENT");
            body.addProperty("message", "expected {\"slots\": {...}}");
            return Reply.json(400, body);
        }
        JsonObject reply;
        JsonObject event;
        long now;
        synchronized (this) {
            revision++;
            equipped.add("slots", slots.deepCopy());
            equipped.add("loadoutRevision", revisionValue());
            equipped.addProperty("updatedAt", Instant.now().toString());
            reply = wrapEquipped();
            event = loadoutEvent();
            now = revision;
        }
        log.info("equipped {} (revision {})", Recording.GSON.toJson(slots), now);
        for (Session session : sessions) {
            if (session.channels().contains(LOADOUT_CHANNEL)) {
                session.send(event.deepCopy());
            }
        }
        return Reply.json(200, reply);
    }

    private synchronized JsonObject wrapEquipped() {
        JsonObject copy = equipped.deepCopy();
        // The capability would have expired since the recording; the client only needs it to be in the future.
        copy.addProperty("capabilityExpiresAt", Instant.now().plus(Duration.ofDays(1)).toString());
        JsonObject body = new JsonObject();
        body.add("equipped", copy);
        return body;
    }

    private JsonPrimitive revisionValue() {
        return revisionIsString ? new JsonPrimitive(String.valueOf(revision)) : new JsonPrimitive(revision);
    }

    private JsonObject loadoutEvent() {
        JsonObject event = loadoutEvent.deepCopy();
        event.addProperty("event_id", UUID.randomUUID().toString());
        event.addProperty("event_time", Instant.now().toString());
        JsonObject payload = event.has("payload") && event.get("payload").isJsonObject()
                ? event.getAsJsonObject("payload")
                : new JsonObject();
        JsonElement recorded = payload.get("loadout_revision");
        payload.add("loadout_revision", recorded != null && recorded.isJsonPrimitive()
                        && recorded.getAsJsonPrimitive().isNumber()
                ? new JsonPrimitive(revision)
                : new JsonPrimitive(String.valueOf(revision)));
        payload.addProperty("user_id", userId);
        event.add("payload", payload);
        return event;
    }

    // Websocket

    void open(Session session) {
        sessions.add(session);
    }

    void closed(Session session) {
        sessions.remove(session);
    }

    JsonObject welcome() {
        JsonObject message = welcome.deepCopy();
        message.addProperty("connection_id", UUID.randomUUID().toString());
        message.addProperty("server_time", Instant.now().toString());
        return message;
    }

    long heartbeatMillis() {
        JsonElement interval = welcome.get("heartbeat_interval_ms");
        return interval != null && interval.isJsonPrimitive() ? interval.getAsLong() : 30_000;
    }

    /** The answer to a {@code subscribe}: what the recording answered for its channel, else that it's subscribed. */
    JsonObject subscribe(JsonObject request) {
        String channel = string(request, "channel");
        JsonObject recorded = subscribeReplies.get(channel);
        JsonObject reply;
        if (recorded != null) {
            reply = recorded.deepCopy();
        } else {
            reply = new JsonObject();
            reply.addProperty("type", "subscribed");
            reply.addProperty("channel", channel);
        }
        if (request.has("id")) {
            reply.add("id", request.get("id").deepCopy());
        }
        return reply;
    }

    // Unanswered

    void noteUnanswered(String what) {
        boolean added;
        synchronized (unanswered) {
            added = unanswered.add(what);
        }
        if (added) {
            log.warn("not in the recording: {}", what);
            unansweredListeners.forEach(listener -> listener.accept(what));
        }
    }

    List<String> unanswered() {
        synchronized (unanswered) {
            return new ArrayList<>(unanswered);
        }
    }

    void onUnanswered(Consumer<String> listener) {
        unansweredListeners.add(listener);
    }

    // Defaults, for a recording without the websocket or without an equipped loadout.

    private static JsonObject defaultWelcome() {
        JsonObject welcome = new JsonObject();
        welcome.addProperty("type", "welcome");
        welcome.addProperty("heartbeat_interval_ms", 30_000);
        return welcome;
    }

    private static JsonObject defaultLoadoutEvent() {
        JsonObject event = new JsonObject();
        event.addProperty("type", "event");
        event.addProperty("channel", LOADOUT_CHANNEL);
        event.addProperty("event_type", "cosmetics.loadout.changed");
        JsonObject payload = new JsonObject();
        payload.addProperty("kind", "changed");
        event.add("payload", payload);
        return event;
    }

    private JsonObject defaultEquipped() {
        JsonObject equipped = new JsonObject();
        JsonObject id = new JsonObject();
        id.addProperty("value", userId);
        equipped.add("userId", id);
        equipped.add("slots", new JsonObject());
        equipped.addProperty("updatedAt", Instant.now().toString());
        equipped.addProperty("loadoutRevision", "1");
        JsonObject wheel = new JsonObject();
        wheel.addProperty("schemaVersion", 1);
        JsonArray pages = new JsonArray();
        JsonObject page = new JsonObject();
        JsonArray slots = new JsonArray();
        for (int i = 0; i < 8; i++) {
            slots.add("");
        }
        page.add("slots", slots);
        pages.add(page);
        wheel.add("pages", pages);
        equipped.add("emoteWheel", wheel);
        equipped.addProperty("maxEmotePages", 1);
        equipped.addProperty("capabilityRevision", "1");
        equipped.add("disabledEmoteAssignments", new JsonArray());
        equipped.addProperty("maxEmoteSlotsPerPage", 8);
        return equipped;
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || !value.isJsonPrimitive() ? "" : value.getAsString();
    }
}
