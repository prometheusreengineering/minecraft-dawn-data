package ing.prometheusreengineer.minecraft.dawn.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExerciseTest {
    private static final String TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c2lnbmF0dXJl";
    private static final Map<String, String> AUTHORIZED = Map.of("Authorization", "Bearer " + TOKEN);
    private static final Map<String, String> TYPES = Map.of(
            "bunnyEars", "COSMETIC_TYPE_HAT", "wizardHat", "COSMETIC_TYPE_HAT", "cape1", "COSMETIC_TYPE_CAPE",
            "wave", "COSMETIC_TYPE_EMOTE");

    @TempDir
    Path dir;

    @Test
    void equipsTheFirstOwnedCosmeticThatIsntWorn() {
        JsonObject worn = slots("{\"COSMETIC_TYPE_CAPE\":{\"value\":\"cape1\"}}");
        Optional<JsonObject> change = Exercise.change(worn, Set.of("wave", "cape1", "wizardHat", "bunnyEars"), TYPES);
        // Not the emote, not the cape already worn; the other slots stay.
        assertEquals(slots("{\"COSMETIC_TYPE_CAPE\":{\"value\":\"cape1\"},\"COSMETIC_TYPE_HAT\":{\"value\":\"bunnyEars\"}}"),
                change.orElseThrow());
        assertEquals(slots("{\"COSMETIC_TYPE_CAPE\":{\"value\":\"cape1\"}}"), worn);
    }

    @Test
    void unequipsWhenThereIsNothingElseToWear() {
        JsonObject worn = slots("{\"COSMETIC_TYPE_CAPE\":{\"value\":\"cape1\"}}");
        assertEquals(new JsonObject(), Exercise.change(worn, Set.of("cape1", "wave", "unknown"), TYPES).orElseThrow());
    }

    @Test
    void doesNothingWithoutAnythingToChange() {
        assertTrue(Exercise.change(new JsonObject(), Set.of("wave"), TYPES).isEmpty());
    }

    @Test
    void changesTheLoadoutOnceDawnHasItAndPutsItBack() throws Exception {
        try (Recorder recorder = new Recorder(dir, true)) {
            DawnLikeClient client = DawnLikeClient.trusting(recorder.pki.ca(), "127.0.0.1", recorder.port());
            try {
                // What Dawn does at startup.
                client.request("GET", "/v2/cosmetics/catalog?page_size=1000", null, AUTHORIZED);
                client.request("GET", "/v2/cosmetics/owned?page_size=100", null, AUTHORIZED);
                DawnLikeClient.Session ws = client.websocket("/v2/ws", AUTHORIZED);
                ws.next(); // hello
                ws.send("{\"type\":\"subscribe\",\"channel\":\"cosmetics.loadout\",\"id\":\"cosmetics.loadout\"}");
                assertTrue(ws.next().contains("subscribed"));
                assertTrue(recorder.backend.loadouts.isEmpty(), "changed before Dawn had its loadout");
                client.request("GET", "/v2/cosmetics/equipped", null, AUTHORIZED);

                Exercise.Result result = recorder.exercise.done().get(20, TimeUnit.SECONDS);
                assertNull(result.skipped());
                assertEquals(slots("{\"COSMETIC_TYPE_HAT\":{\"value\":\"bunnyEars\"}}"), result.changedTo());
                assertEquals(new JsonObject(), result.restored());
                assertEquals(List.of("{\"slots\":{\"COSMETIC_TYPE_HAT\":{\"value\":\"bunnyEars\"}}}", "{\"slots\":{}}"),
                        recorder.backend.loadouts);
                // Sent as Dawn: with its token.
                assertEquals("Bearer " + TOKEN, recorder.backend.authorizations.get(
                        recorder.backend.authorizations.size() - 1));
                // Dawn heard about both changes.
                assertTrue(ws.next().contains("cosmetics.loadout.changed"));
                assertTrue(ws.next().contains("cosmetics.loadout.changed"));
                ws.close();
            } finally {
                client.close();
            }

            List<JsonObject> changes = recorder.lines().stream()
                    .filter(line -> line.has("exercise"))
                    .toList();
            assertEquals(2, changes.size());
            assertEquals("PUT", changes.get(0).get("method").getAsString());
            assertEquals(200, changes.get(0).get("status").getAsInt());
            assertEquals(JsonParser.parseString("{\"slots\":{}}"), changes.get(1).get("request"));
            assertFalse(recorder.text().contains(TOKEN));
        }
    }

    @Test
    void aRecordingWithoutALoadoutChangeIsntReplayable() throws Exception {
        List<JsonObject> lines = SanitizerTest.session();
        lines.removeIf(line -> "PUT".equals(line.has("method") ? line.get("method").getAsString() : ""));
        lines.add(SanitizerTest.http("GET", "/v2/cosmetics/equipped", null, "{\"equipped\": {\"slots\": {}}}"));
        lines.add(SanitizerTest.ws("server", "{\"type\": \"welcome\"}"));
        Recording published = Sanitizer.sanitize(new Recording(SanitizerTest.header(), lines));
        assertEquals(List.of("PUT /v2/cosmetics/equipped", "a subscription to cosmetics.loadout"),
                Replayable.missing(published));

        lines.add(SanitizerTest.http("PUT", "/v2/cosmetics/equipped", "{\"slots\": {}}",
                "{\"equipped\": {\"slots\": {}}}"));
        lines.add(SanitizerTest.ws("server",
                "{\"type\": \"subscribed\", \"channel\": \"cosmetics.loadout\", \"id\": \"cosmetics.loadout\"}"));
        assertEquals(List.of(), Replayable.missing(Sanitizer.sanitize(new Recording(SanitizerTest.header(), lines))));
    }

    private static JsonObject slots(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }
}
