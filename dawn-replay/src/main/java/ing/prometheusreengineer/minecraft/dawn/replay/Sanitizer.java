package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cuts a raw recording down to what a replay needs and nothing that says whose session it was, before it's published.
 * It works from allowlists, so whatever Dawn adds later is dropped until it's added here:
 *
 * <ul>
 *   <li>Only the {@link #ENDPOINTS} listed are kept, and only their JSON bodies. The public ones (the catalog, the
 *       loader's manifest) are the same for everyone and kept as they are; the account's own are scrubbed.
 *   <li>Scrubbing keeps the shape of every body, so Dawn still parses it, but not its values: the account's id and names
 *       become {@link #USER_ID} and {@link #USER_NAME}, lists of other people and of the account's history are
 *       emptied, times become {@link #TIME}, pagination tokens become {@code page-N}, and any other string is blanked
 *       unless it's an enum constant, a number, or one of the values replay needs (cosmetic ids, loadout slots, websocket
 *       channels and message types).
 *   <li>Of the websocket, the protocol is kept (welcome, subscriptions and their answers, pings), and of the server's
 *       pushes only the wardrobe's ({@link #EVENT_CHANNELS}): the others carry messages, friends and trades.
 *   <li>Login calls are dropped; serve mode answers them itself.
 * </ul>
 *
 * <p>The result is then checked: if the account's id or a name, a JWT or a bearer token is still anywhere outside the
 * public bodies, {@link #sanitize} refuses rather than publish it.
 */
final class Sanitizer {
    static final String USER_ID = "00000000-0000-4000-8000-00000000da00";
    static final String USER_NAME = "PrometheusTest";
    static final String TIME = "2026-01-01T00:00:00Z";

    enum Kind {
        /** The same for every account: kept as recorded. */
        PUBLIC,
        /** The account's own: scrubbed. */
        PERSONAL
    }

    record Endpoint(Pattern method, Pattern path, Kind kind) {
        Endpoint(String method, String path, Kind kind) {
            this(Pattern.compile(method), Pattern.compile(path), kind);
        }

        boolean matches(String method, String path) {
            return this.method.matcher(method).matches() && this.path.matcher(Recording.bare(path)).matches();
        }
    }

    static final List<Endpoint> ENDPOINTS = List.of(
            new Endpoint("GET", "/v2/deployments/game/[^/]+/[^/]+/manifest\\.json", Kind.PUBLIC),
            new Endpoint("GET", "/v2/cosmetics/catalog", Kind.PUBLIC),
            new Endpoint("GET", "/v2/cosmetics/owned", Kind.PERSONAL),
            new Endpoint("GET|PUT", "/v2/cosmetics/equipped", Kind.PERSONAL),
            new Endpoint("GET", "/v2/profile/me", Kind.PERSONAL),
            new Endpoint("GET", "/v2/policy/me/effective", Kind.PERSONAL),
            new Endpoint("GET", "/v2/policy/bans", Kind.PERSONAL),
            new Endpoint("GET", "/v2/friends", Kind.PERSONAL),
            new Endpoint("GET", "/v2/friends/requests", Kind.PERSONAL),
            new Endpoint("GET", "/v3/trade", Kind.PERSONAL),
            new Endpoint("GET", "/v2/communication/settings", Kind.PERSONAL),
            new Endpoint("PUT", "/v2/presence/me/(location|status)", Kind.PERSONAL),
            new Endpoint("GET", "/v2/profiling/config", Kind.PERSONAL),
            new Endpoint("GET", "/v2/discord/me", Kind.PERSONAL));

    /** The channels whose server events are kept. */
    static final Set<String> EVENT_CHANNELS = Set.of("cosmetics.loadout", "cosmetics.owned");

    // Other people, or the account's history: emptied whatever they hold.
    private static final Set<String> EMPTIED = Set.of(
            "friendships",
            "friendRequests",
            "trades",
            "bans",
            "mutedConversationIds",
            "mutedServerInviteUserIds",
            "socialLinks",
            "customFields");

    // Strings under these keys are kept (after the id and names are replaced): replay needs them, and they're the
    // catalog's ids, loadout slots and protocol words rather than anything the account wrote.
    private static final Set<String> KEPT_UNDER = Set.of("cosmeticId", "slots", "emoteWheel", "namePresentation");
    private static final Set<String> KEPT_KEYS = Set.of("type", "channel", "id", "event_type", "kind", "code", "message");

    private static final Set<String> PAGE_TOKEN_KEYS = Set.of("nextPageToken", "next_page_token");
    private static final Set<String> PAGE_TOKEN_PARAMETERS = Set.of("page_token", "page.page_token", "pageToken");

    private static final Pattern ENUM = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final Pattern INTEGER = Pattern.compile("-?\\d+");
    private static final Pattern TIMESTAMP = Pattern.compile("\\d{4}-\\d\\d-\\d\\dT[0-9:.]+(Z|[+-]\\d\\d:?\\d\\d)?");
    private static final Pattern PARAMETER_VALUE = Pattern.compile("[A-Za-z0-9_.-]*");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*");

    /** Whose session it was, from its {@code profile/me}: the id and the names to replace. */
    record Identity(String userId, Set<String> names) {
        static Identity of(Recording recording) {
            for (JsonObject line : recording.lines()) {
                if (!"http".equals(Recording.type(line))
                        || !"GET".equals(string(line, "method"))
                        || !"/v2/profile/me".equals(Recording.bare(string(line, "path")))
                        || !line.has("body")
                        || !line.get("body").isJsonObject()) {
                    continue;
                }
                JsonObject profile = line.getAsJsonObject("body").getAsJsonObject("profile");
                if (profile == null || !profile.has("userId")) {
                    continue;
                }
                String userId = profile.getAsJsonObject("userId").get("value").getAsString();
                Set<String> names = new LinkedHashSet<>();
                for (String field : List.of("javaUsername", "displayName", "bedrockGamertag")) {
                    String name = profile.has(field) && profile.get(field).isJsonPrimitive()
                            ? profile.get(field).getAsString()
                            : "";
                    if (!name.isBlank() && !ENUM.matcher(name).matches()) {
                        names.add(name);
                    }
                }
                return new Identity(userId, Set.copyOf(names));
            }
            throw new IllegalArgumentException(
                    "the recording has no profile/me, so it can't tell whose session it is; record a whole session");
        }
    }

    private final Identity identity;
    private final Pattern userId;
    private final Map<String, String> pageTokens = new HashMap<>();

    private Sanitizer(Identity identity) {
        this.identity = identity;
        this.userId = Pattern.compile(Pattern.quote(identity.userId()), Pattern.CASE_INSENSITIVE);
    }

    /** The published form of {@code raw}; fails rather than return one that still says whose session it was. */
    static Recording sanitize(Recording raw) {
        Identity identity = Identity.of(raw);
        Sanitizer sanitizer = new Sanitizer(identity);
        JsonObject header = raw.header().deepCopy();
        header.addProperty("sanitized", true);
        List<JsonObject> lines = new ArrayList<>();
        for (JsonObject line : raw.lines()) {
            JsonObject kept = sanitizer.line(line);
            if (kept != null) {
                lines.add(kept);
            }
        }
        Recording published = new Recording(header, List.copyOf(lines));
        check(published, identity);
        return published;
    }

    private JsonObject line(JsonObject line) {
        return switch (Recording.type(line)) {
            case "http" -> http(line);
            case "ws-open" -> copy(line, "type", "t", "conn", "path", "status");
            case "ws-close" -> copy(line, "type", "t", "conn", "by", "code");
            case "ws" -> ws(line);
            default -> null;
        };
    }

    private JsonObject http(JsonObject line) {
        String method = string(line, "method");
        String path = string(line, "path");
        if (line.has("error") || line.has("redacted") || !line.has("status")) {
            return null;
        }
        Endpoint endpoint = ENDPOINTS.stream()
                .filter(candidate -> candidate.matches(method, path))
                .findFirst()
                .orElse(null);
        if (endpoint == null) {
            return null;
        }
        JsonObject out = copy(line, "type", "t", "method", "status", "contentType");
        if (endpoint.kind() == Kind.PUBLIC) {
            out.addProperty("path", path);
            for (String body : List.of("request", "body")) {
                for (String form : List.of("", "Text", "Base64")) {
                    if (line.has(body + form)) {
                        out.add(body + form, line.get(body + form).deepCopy());
                    }
                }
            }
            return out;
        }
        out.addProperty("path", path(path));
        for (String body : List.of("request", "body")) {
            if (line.has(body)) {
                out.add(body, scrub(line.get(body), new ArrayList<>()));
            }
        }
        return out;
    }

    private JsonObject ws(JsonObject line) {
        if (!line.has("message") || !line.get("message").isJsonObject()) {
            return null; // Not JSON: nothing the protocol uses.
        }
        JsonObject message = line.getAsJsonObject("message");
        if ("server".equals(string(line, "from"))
                && "event".equals(string(message, "type"))
                && !EVENT_CHANNELS.contains(string(message, "channel"))) {
            return null;
        }
        JsonObject out = copy(line, "type", "t", "conn", "from");
        out.add("message", scrub(message, new ArrayList<>()));
        return out;
    }

    private String path(String path) {
        int query = path.indexOf('?');
        String bare = replaceUserId(query < 0 ? path : path.substring(0, query));
        if (query < 0) {
            return bare;
        }
        StringBuilder out = new StringBuilder(bare).append('?');
        String[] parameters = path.substring(query + 1).split("&", -1);
        for (int i = 0; i < parameters.length; i++) {
            String parameter = parameters[i];
            int equals = parameter.indexOf('=');
            String name = equals < 0 ? parameter : parameter.substring(0, equals);
            String value = equals < 0 ? null : parameter.substring(equals + 1);
            if (i > 0) {
                out.append('&');
            }
            out.append(name);
            if (value != null) {
                out.append('=');
                if (PAGE_TOKEN_PARAMETERS.contains(name)) {
                    out.append(pageToken(value));
                } else if (PARAMETER_VALUE.matcher(value).matches()) {
                    out.append(replaceUserId(value));
                }
            }
        }
        return out.toString();
    }

    private JsonElement scrub(JsonElement element, List<String> keys) {
        if (element == null || element.isJsonNull()) {
            return element;
        }
        String key = keys.isEmpty() ? "" : keys.get(keys.size() - 1);
        if (element.isJsonObject()) {
            if (EMPTIED.contains(key)) {
                return new JsonObject();
            }
            JsonObject out = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                keys.add(entry.getKey());
                out.add(entry.getKey(), scrub(entry.getValue(), keys));
                keys.remove(keys.size() - 1);
            }
            return out;
        }
        if (element.isJsonArray()) {
            JsonArray out = new JsonArray();
            if (EMPTIED.contains(key)) {
                return out;
            }
            for (JsonElement item : element.getAsJsonArray()) {
                out.add(scrub(item, keys));
            }
            return out;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (!primitive.isString()) {
            return primitive; // Numbers and booleans: counts, limits and flags.
        }
        return new JsonPrimitive(string(primitive.getAsString(), keys));
    }

    private String string(String value, List<String> keys) {
        String key = keys.isEmpty() ? "" : keys.get(keys.size() - 1);
        if (PAGE_TOKEN_KEYS.contains(key)) {
            return pageToken(value);
        }
        for (String name : identity.names()) {
            if (value.equalsIgnoreCase(name)) {
                return USER_NAME;
            }
        }
        String replaced = replaceUserId(value);
        if (KEPT_KEYS.contains(key) || keys.stream().anyMatch(KEPT_UNDER::contains)) {
            return replaced;
        }
        if (replaced.isEmpty()
                || replaced.equals(USER_ID)
                || ENUM.matcher(replaced).matches()
                || INTEGER.matcher(replaced).matches()) {
            return replaced;
        }
        if (TIMESTAMP.matcher(replaced).matches()) {
            return TIME;
        }
        return "";
    }

    private String replaceUserId(String value) {
        return userId.matcher(value).replaceAll(Matcher.quoteReplacement(USER_ID));
    }

    // Pagination tokens are the server's opaque cursors: each becomes page-N, the same N wherever it appears, so a
    // replay still finds the next page by its query.
    private String pageToken(String token) {
        if (token.isEmpty()) {
            return token;
        }
        return pageTokens.computeIfAbsent(token, unused -> "page-" + (pageTokens.size() + 1));
    }

    private static JsonObject copy(JsonObject line, String... keys) {
        JsonObject out = new JsonObject();
        for (String key : keys) {
            if (line.has(key)) {
                out.add(key, line.get(key).deepCopy());
            }
        }
        return out;
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || !value.isJsonPrimitive() ? "" : value.getAsString();
    }

    /** Fails if {@code published} still holds the account's id or a name outside the public bodies, or any token. */
    static void check(Recording published, Identity identity) {
        List<String> needles = new ArrayList<>();
        needles.add(identity.userId().toLowerCase(Locale.ROOT));
        identity.names().forEach(name -> needles.add(name.toLowerCase(Locale.ROOT)));
        int number = 1;
        for (JsonObject line : published.lines()) {
            number++;
            String text = Recording.GSON.toJson(line);
            if (JWT.matcher(text).find() || text.toLowerCase(Locale.ROOT).contains("bearer ")) {
                throw new IllegalStateException("line " + number + " of the sanitized recording holds a token");
            }
            if (isPublic(line)) {
                continue;
            }
            String lower = text.toLowerCase(Locale.ROOT);
            for (String needle : needles) {
                if (lower.contains(needle)) {
                    throw new IllegalStateException("line " + number + " of the sanitized recording ("
                            + Recording.type(line) + " " + string(line, "path")
                            + ") still holds the account's id or a name; extend Sanitizer");
                }
            }
        }
    }

    private static boolean isPublic(JsonObject line) {
        if (!"http".equals(Recording.type(line))) {
            return false;
        }
        String method = string(line, "method");
        String path = string(line, "path");
        return ENDPOINTS.stream()
                .anyMatch(endpoint -> endpoint.kind() == Kind.PUBLIC && endpoint.matches(method, path));
    }
}
