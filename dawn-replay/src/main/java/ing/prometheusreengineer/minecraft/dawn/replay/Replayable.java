package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * What a published recording must hold for the patch's CI to check the wardrobe against it: the account's profile,
 * the catalog, what it owns and wears, a loadout change with the backend's push about it, and the websocket's welcome
 * and loadout subscription. A recording without them (Dawn changed, the sign-in failed, the loadout change didn't
 * happen) isn't published, so the last good one stays.
 */
final class Replayable {
    private Replayable() {}

    private static final Map<String, Predicate<JsonObject>> NEEDED = new LinkedHashMap<>();

    static {
        NEEDED.put("GET /v2/profile/me", http("GET", "/v2/profile/me"));
        NEEDED.put("GET /v2/cosmetics/catalog", http("GET", "/v2/cosmetics/catalog"));
        NEEDED.put("GET /v2/cosmetics/owned", http("GET", "/v2/cosmetics/owned"));
        NEEDED.put("GET " + Exercise.EQUIPPED, http("GET", Exercise.EQUIPPED));
        NEEDED.put("PUT " + Exercise.EQUIPPED, http("PUT", Exercise.EQUIPPED));
        NEEDED.put("the websocket's welcome", server(message -> "welcome".equals(string(message, "type"))));
        NEEDED.put("a subscription to " + Exercise.LOADOUT_CHANNEL, server(message ->
                "subscribed".equals(string(message, "type"))
                        && Exercise.LOADOUT_CHANNEL.equals(string(message, "channel"))));
        NEEDED.put("a " + Exercise.LOADOUT_CHANGED + " push", server(message ->
                "event".equals(string(message, "type"))
                        && Exercise.LOADOUT_CHANGED.equals(string(message, "event_type"))));
    }

    /** What {@code recording} lacks, in words; empty when it can be replayed. */
    static List<String> missing(Recording recording) {
        List<String> missing = new ArrayList<>();
        NEEDED.forEach((what, present) -> {
            if (recording.lines().stream().noneMatch(present)) {
                missing.add(what);
            }
        });
        return missing;
    }

    private static Predicate<JsonObject> http(String method, String path) {
        return line -> "http".equals(Recording.type(line))
                && method.equals(string(line, "method"))
                && path.equals(Recording.bare(string(line, "path")))
                && line.has("status")
                && line.get("status").getAsInt() == 200;
    }

    private static Predicate<JsonObject> server(Predicate<JsonObject> message) {
        return line -> "ws".equals(Recording.type(line))
                && "server".equals(string(line, "from"))
                && line.has("message")
                && line.get("message").isJsonObject()
                && message.test(line.getAsJsonObject("message"));
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }
}
