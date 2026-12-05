package ing.prometheusreengineer.minecraft.dawn.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecordServerTest {
    private static final String TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c2lnbmF0dXJl";
    private static final Map<String, String> AUTHORIZED = Map.of("Authorization", "Bearer " + TOKEN);

    @TempDir
    Path dir;

    private Recorder recorder;
    private DawnLikeClient client;

    @BeforeEach
    void start() throws Exception {
        recorder = new Recorder(dir);
        client = DawnLikeClient.trusting(recorder.pki.ca(), "127.0.0.1", recorder.port());
    }

    @AfterEach
    void stop() throws Exception {
        client.close();
        recorder.close();
    }

    @Test
    void forwardsRestAndRecordsItWithoutHeaders() throws Exception {
        DawnLikeClient.Response response = client.request("GET", "/v2/profile/me", null, AUTHORIZED);
        assertEquals(200, response.status());
        assertTrue(response.body().contains("Tester"), response.body());
        assertEquals(List.of("Bearer " + TOKEN), recorder.backend.authorizations);

        JsonObject line = recorder.await(Recorder.type("http"));
        assertEquals("GET", line.get("method").getAsString());
        assertEquals("/v2/profile/me", line.get("path").getAsString());
        assertEquals(200, line.get("status").getAsInt());
        assertEquals("Tester", line.getAsJsonObject("body").getAsJsonObject("user").get("username").getAsString());
        assertFalse(recorder.text().contains(TOKEN));
        assertFalse(recorder.text().toLowerCase().contains("bearer"));
        assertEquals("recording", recorder.lines().get(0).get("type").getAsString());
    }

    @Test
    void recordsRequestBodies() throws Exception {
        String loadout = "{\"slots\":{\"cape\":\"COSMETIC_1\"}}";
        DawnLikeClient.Response response = client.request("PUT", "/v2/cosmetics/equipped", loadout, AUTHORIZED);
        assertEquals(loadout, response.body());

        JsonObject line = recorder.await(Recorder.type("http"));
        assertEquals(JsonParser.parseString(loadout), line.get("request"));
        assertEquals(JsonParser.parseString(loadout), line.get("body"));
    }

    @Test
    void passesLoginThroughButNeverRecordsIt() throws Exception {
        DawnLikeClient.Response response =
                client.request("GET", "/v2/minecraft/has-joined/SomePlayer?token=server-hash", null, Map.of());
        // The game gets the real answer...
        assertEquals(TestBackend.HAS_JOINED_ANSWER, response.body());

        // ...the recording only that it happened.
        JsonObject line = recorder.await(Recorder.type("http"));
        assertEquals("/v2/minecraft/has-joined/<redacted>", line.get("path").getAsString());
        assertTrue(line.get("redacted").getAsBoolean());
        assertFalse(line.has("body"));
        String text = recorder.text();
        for (String secret : List.of("SomePlayer", "server-hash", "refresh-secret", "eyJ")) {
            assertFalse(text.contains(secret), secret);
        }
    }

    @Test
    void relaysTheWebsocketBothWaysAndRecordsIt() throws Exception {
        DawnLikeClient.Session session = client.websocket("/v2/ws", AUTHORIZED);
        // The backend's first message waits for the client's side to open, so it isn't lost.
        String hello = session.next();
        assertTrue(hello.contains("\"hello\""), hello);
        session.send("{\"op\":\"players.tracked\",\"id\":1}");
        String echo = session.next();
        assertTrue(echo.contains("players.tracked"), echo);
        session.close();

        assertEquals(List.of("Bearer " + TOKEN), recorder.backend.authorizations);
        recorder.await(Recorder.type("ws-close"));
        List<JsonObject> lines = recorder.lines();
        JsonObject open = lines.get(1);
        assertEquals("ws-open", open.get("type").getAsString());
        assertEquals("/v2/ws", open.get("path").getAsString());
        assertEquals(101, open.get("status").getAsInt());

        List<JsonObject> messages = lines.stream().filter(Recorder.type("ws")).toList();
        assertEquals(List.of("server", "client", "server"),
                messages.stream().map(m -> m.get("from").getAsString()).toList());
        assertEquals(Redaction.REDACTED,
                messages.get(0).getAsJsonObject("message").get("session").getAsString());
        assertEquals("players.tracked",
                messages.get(1).getAsJsonObject("message").get("op").getAsString());
        assertNotEquals(-1, open.get("conn").getAsInt());
        assertFalse(recorder.text().contains(TOKEN));
    }

    @Test
    void refusedWebsocketGetsTheBackendsStatus() throws Exception {
        ExecutionException refused =
                assertThrows(ExecutionException.class, () -> client.websocket("/v2/ws", Map.of("Authorization", "none")));
        int status = DawnLikeClient.refusedStatus(refused);
        assertTrue(status >= 400 && status < 500, String.valueOf(status));

        JsonObject open = recorder.await(Recorder.type("ws-open"));
        assertEquals(status, open.get("status").getAsInt());
        assertFalse(open.has("error"));
    }
}
