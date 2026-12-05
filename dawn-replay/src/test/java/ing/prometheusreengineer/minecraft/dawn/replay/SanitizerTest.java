package ing.prometheusreengineer.minecraft.dawn.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SanitizerTest {
    static final String USER = "c0ffee00-1234-4abc-8def-0123456789ab";
    static final String NAME = "Alice_Real";

    @TempDir
    Path dir;

    /** A made-up raw session with everything a real one can leak. */
    static List<JsonObject> session() {
        return new ArrayList<>(List.of(
                login("/v2/minecraft/server-id"),
                login("/v2/minecraft/has-joined/<redacted>"),
                http("GET", "/v2/profile/me", null, """
                        {"profile": {"userId": {"value": "%s"}, "javaUsername": "%s", "displayName": "%s",
                         "bedrockGamertag": "Alice Bedrock", "nameDisplay": "NAME_DISPLAY_JAVA", "bio": "hi, I'm Alice",
                         "avatarUrl": "https://cdn.example/alice.png", "socialLinks": {"twitter": "@alice"},
                         "createdAt": "2021-03-04T05:06:07Z", "viewCount": "12", "privacy": "PRIVACY_PUBLIC"}}
                        """.formatted(USER, NAME, NAME)),
                http("GET", "/v2/cosmetics/catalog?page_size=1000", null, """
                        {"items": [{"id": {"value": "bunnyEars"}, "description": "Made by Alice_Real"}]}
                        """),
                http("GET", "/v2/cosmetics/owned?page_size=100", null, """
                        {"ownerships": [{"userId": {"value": "%s"}, "cosmeticId": {"value": "bunnyEars"},
                          "grantedAt": "2024-01-02T03:04:05Z", "grantedBy": "GRANT_SOURCE_PURCHASE",
                          "sourceRef": "order-98765"}], "page": {"nextPageToken": "opaque+Cursor==", "totalCount": 2}}
                        """.formatted(USER)),
                http("GET", "/v2/cosmetics/owned?page_size=100&page_token=opaque+Cursor==", null, """
                        {"ownerships": [{"userId": {"value": "%s"}, "cosmeticId": {"value": "wizardHat"}}],
                         "page": {"nextPageToken": "", "totalCount": 2}}
                        """.formatted(USER)),
                http("PUT", "/v2/cosmetics/equipped", """
                        {"slots": {"COSMETIC_TYPE_HAT": {"value": "bunnyEars"}}}
                        """, """
                        {"equipped": {"userId": {"value": "%s"}, "slots": {"COSMETIC_TYPE_HAT": {"value": "bunnyEars"}},
                          "loadoutRevision": "3", "emoteWheel": {"pages": [{"slots": ["wave", ""]}]}}}
                        """.formatted(USER)),
                http("GET", "/v2/friends?page_size=100", null, """
                        {"friendships": [{"userId": {"value": "f0f0f0f0-0000-4000-8000-000000000000"},
                          "name": "Bob"}], "page": {"nextPageToken": "", "totalCount": 1}}
                        """),
                http("GET", "/v2/gameplay/me/streak", null, """
                        {"streak": {"userId": {"value": "%s"}, "currentStreak": 4}}
                        """.formatted(USER)),
                ws("client", """
                        {"type": "subscribe", "channel": "trade.updates.v3:%s", "id": "trade.updates.v3:%s"}
                        """.formatted(USER, USER)),
                ws("server", """
                        {"type": "event", "channel": "messages.received", "event_type": "message.created",
                         "payload": {"from": "Bob", "text": "hey Alice, meet at 5"}}
                        """),
                ws("server", """
                        {"type": "event", "channel": "cosmetics.loadout", "event_id": "8d1c2b9e-0000-4000-8000-1",
                         "event_time": "2026-12-05T10:00:00Z", "event_type": "cosmetics.loadout.changed",
                         "payload": {"kind": "changed", "loadout_revision": "3", "user_id": "%s"}}
                        """.formatted(USER))));
    }

    @Test
    void keepsWhatReplayNeedsAndNothingOfTheAccount() throws Exception {
        Recording published = Sanitizer.sanitize(new Recording(header(), session()));
        String text = String.join("\n", published.lines().stream().map(Recording.GSON::toJson).toList());

        // The catalog is public and kept as it is, even where it happens to hold the name.
        JsonObject catalog = find(published, path("/v2/cosmetics/catalog?page_size=1000"));
        assertEquals("Made by Alice_Real", catalog.getAsJsonObject("body").getAsJsonArray("items").get(0)
                .getAsJsonObject().get("description").getAsString());
        // Nothing else holds the account.
        String personal = text.replace(Recording.GSON.toJson(catalog), "");
        for (String leak : List.of(USER, NAME, "Alice", "alice", "order-98765", "Bob", "meet at 5", "Cursor")) {
            assertFalse(personal.contains(leak), leak + " in\n" + personal);
        }
        assertTrue(published.header().get("sanitized").getAsBoolean());

        JsonObject profile = find(published, path("/v2/profile/me")).getAsJsonObject("body").getAsJsonObject("profile");
        assertEquals(Sanitizer.USER_ID, profile.getAsJsonObject("userId").get("value").getAsString());
        assertEquals(Sanitizer.USER_NAME, profile.get("javaUsername").getAsString());
        assertEquals(Sanitizer.USER_NAME, profile.get("bedrockGamertag").getAsString());
        assertEquals("NAME_DISPLAY_JAVA", profile.get("nameDisplay").getAsString());
        assertEquals("", profile.get("bio").getAsString());
        assertEquals(new JsonObject(), profile.get("socialLinks"));
        assertEquals(Sanitizer.TIME, profile.get("createdAt").getAsString());
        assertEquals("12", profile.get("viewCount").getAsString());

        // Pages still chain: the cursor became page-1 in the body and in the next request.
        JsonObject owned = find(published, path("/v2/cosmetics/owned?page_size=100")).getAsJsonObject("body");
        assertEquals("page-1", owned.getAsJsonObject("page").get("nextPageToken").getAsString());
        find(published, path("/v2/cosmetics/owned?page_size=100&page_token=page-1"));
        JsonObject ownership = owned.getAsJsonArray("ownerships").get(0).getAsJsonObject();
        assertEquals("bunnyEars", ownership.getAsJsonObject("cosmeticId").get("value").getAsString());
        assertEquals("GRANT_SOURCE_PURCHASE", ownership.get("grantedBy").getAsString());
        assertEquals("", ownership.get("sourceRef").getAsString());

        JsonObject equipped = find(published, path("/v2/cosmetics/equipped"));
        assertEquals(JsonParser.parseString("{\"slots\":{\"COSMETIC_TYPE_HAT\":{\"value\":\"bunnyEars\"}}}"),
                equipped.get("request"));
        assertEquals("wave", equipped.getAsJsonObject("body").getAsJsonObject("equipped").getAsJsonObject("emoteWheel")
                .getAsJsonArray("pages").get(0).getAsJsonObject().getAsJsonArray("slots").get(0).getAsString());

        JsonObject friends = find(published, path("/v2/friends?page_size=100")).getAsJsonObject("body");
        assertEquals(0, friends.getAsJsonArray("friendships").size());

        // Login calls and endpoints off the list are gone; so are pushes off the wardrobe's channels.
        assertTrue(published.lines().stream().noneMatch(line -> line.has("path")
                && (line.get("path").getAsString().contains("has-joined")
                        || line.get("path").getAsString().contains("streak"))));
        assertTrue(published.lines().stream().noneMatch(line -> text(line).contains("messages.received")));

        JsonObject subscribe = find(published, line -> text(line).contains("subscribe")).getAsJsonObject("message");
        assertEquals("trade.updates.v3:" + Sanitizer.USER_ID, subscribe.get("channel").getAsString());
        JsonObject event = find(published, line -> text(line).contains("cosmetics.loadout.changed"))
                .getAsJsonObject("message");
        assertEquals(Sanitizer.USER_ID, event.getAsJsonObject("payload").get("user_id").getAsString());
        assertEquals("3", event.getAsJsonObject("payload").get("loadout_revision").getAsString());
    }

    @Test
    void refusesWhatItCannotClean() {
        // A kept value (a channel) with the name inside it: the check catches what the rules don't.
        List<JsonObject> lines = session();
        lines.add(ws("client", "{\"type\": \"subscribe\", \"channel\": \"chat:" + NAME + "\", \"id\": \"x\"}"));
        IllegalStateException refused =
                assertThrows(IllegalStateException.class, () -> Sanitizer.sanitize(new Recording(header(), lines)));
        assertTrue(refused.getMessage().contains("extend Sanitizer"), refused.getMessage());
    }

    @Test
    void refusesATokenAnywhere() {
        List<JsonObject> lines = session();
        lines.add(http("GET", "/v2/cosmetics/catalog?page_size=1000", null,
                "{\"items\": [], \"note\": \"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln\"}"));
        assertThrows(IllegalStateException.class, () -> Sanitizer.sanitize(new Recording(header(), lines)));
    }

    @Test
    void needsTheProfileToKnowWhoseSessionItIs() {
        List<JsonObject> lines = session();
        lines.removeIf(line -> text(line).contains("/v2/profile/me"));
        assertThrows(IllegalArgumentException.class, () -> Sanitizer.sanitize(new Recording(header(), lines)));
    }

    @Test
    void writesAndReadsBack() throws Exception {
        Recording published = Sanitizer.sanitize(new Recording(header(), session()));
        Path file = dir.resolve("published.jsonl");
        published.write(file);
        assertEquals(published, Recording.read(file));
    }

    static JsonObject header() {
        JsonObject header = RecordingWriter.line("recording");
        header.addProperty("version", RecordingWriter.VERSION);
        header.addProperty("recordedAt", "2026-12-05T10:00:00Z");
        header.addProperty("upstream", "https://api.dawn.gg");
        return header;
    }

    static JsonObject http(String method, String path, String request, String body) {
        JsonObject line = RecordingWriter.line("http");
        line.addProperty("t", 1);
        line.addProperty("method", method);
        line.addProperty("path", path);
        if (request != null) {
            line.add("request", JsonParser.parseString(request));
        }
        line.addProperty("status", 200);
        line.addProperty("contentType", "application/json");
        if (body != null) {
            line.add("body", JsonParser.parseString(body));
        }
        return line;
    }

    static JsonObject login(String path) {
        JsonObject line = http("GET", path, null, null);
        line.addProperty("redacted", true);
        return line;
    }

    static JsonObject ws(String from, String message) {
        JsonObject line = RecordingWriter.line("ws");
        line.addProperty("t", 2);
        line.addProperty("conn", 1);
        line.addProperty("from", from);
        line.add("message", JsonParser.parseString(message));
        return line;
    }

    static Predicate<JsonObject> path(String path) {
        return line -> line.has("path") && line.get("path").getAsString().equals(path);
    }

    static JsonObject find(Recording recording, Predicate<JsonObject> wanted) {
        return recording.lines().stream().filter(wanted).findFirst().orElseThrow(() -> new AssertionError(
                "no such line in " + recording.lines()));
    }

    private static String text(JsonObject line) {
        return Recording.GSON.toJson(line);
    }
}
