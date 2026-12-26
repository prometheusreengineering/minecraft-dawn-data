package ing.prometheusreengineer.minecraft.dawn.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Serve mode, played from the published form of {@link SanitizerTest}'s session, as a Dawn-like client sees it. */
class ServeServerTest {
    private static final Map<String, String> AUTHORIZED = Map.of("Authorization", "Bearer test");

    @TempDir
    Path manifests;

    private ReplayBackend backend;
    private TlsServer server;
    private DawnLikeClient client;

    @BeforeEach
    void start() throws Exception {
        List<JsonObject> lines = SanitizerTest.session();
        lines.add(SanitizerTest.http("GET", "/v2/cosmetics/equipped", null, """
                {"equipped": {"userId": {"value": "%s"}, "slots": {"COSMETIC_TYPE_HAT": {"value": "bunnyEars"}},
                  "loadoutRevision": "3", "capabilityExpiresAt": "2026-12-05T10:00:00Z"}}
                """.formatted(SanitizerTest.USER)));
        lines.add(SanitizerTest.ws("server", """
                {"type": "welcome", "connection_id": "x", "server_time": "2026-12-05T10:00:00Z",
                 "heartbeat_interval_ms": 30000}
                """));
        lines.add(SanitizerTest.ws("server", """
                {"type": "error", "id": "presence", "channel": "presence", "code": "PERMISSION_DENIED",
                 "message": "subscription denied"}
                """));
        Recording published = Sanitizer.sanitize(new Recording(SanitizerTest.header(), lines));

        backend = new ReplayBackend(published, manifests);
        Pki pki = Pki.generate(List.of(DawnLikeClient.HOST));
        server = TlsServer.serve(new InetSocketAddress("127.0.0.1", 0), pki.serverContext(), backend);
        client = DawnLikeClient.trusting(pki.ca(), "127.0.0.1", server.port());
    }

    @AfterEach
    void stop() {
        client.close();
        server.close();
    }

    @Test
    void answersRestFromTheRecording() throws Exception {
        DawnLikeClient.Response catalog = client.request("GET", "/v2/cosmetics/catalog?page_size=1000", null, AUTHORIZED);
        assertEquals(200, catalog.status());
        assertTrue(catalog.body().contains("bunnyEars"), catalog.body());

        // Pages chain by their pseudonymous cursors.
        JsonObject first = json(client.request("GET", "/v2/cosmetics/owned?page_size=100", null, AUTHORIZED));
        String next = first.getAsJsonObject("page").get("nextPageToken").getAsString();
        JsonObject second = json(client.request(
                "GET", "/v2/cosmetics/owned?page_size=100&page_token=" + next, null, AUTHORIZED));
        assertEquals("wizardHat", second.getAsJsonArray("ownerships").get(0).getAsJsonObject()
                .getAsJsonObject("cosmeticId").get("value").getAsString());

        // Off the recording: a 404, and listed.
        DawnLikeClient.Response missing = client.request("GET", "/v2/gameplay/me/streak", null, AUTHORIZED);
        assertEquals(404, missing.status());
        assertEquals(List.of("GET /v2/gameplay/me/streak"), backend.unanswered());
    }

    @Test
    void answersManifestsNotRecordedFromTheFolder() throws Exception {
        Files.createDirectories(manifests.resolve("1.8.9-forge"));
        Files.writeString(manifests.resolve("1.8.9-forge/manifest.json"), "{\"minecraft_version\": \"1.8.9\"}");

        DawnLikeClient.Response manifest =
                client.request("GET", "/v2/deployments/game/stable/1.8.9-forge/manifest.json", null, Map.of());
        assertEquals(200, manifest.status());
        assertEquals("1.8.9", json(manifest).get("minecraft_version").getAsString());

        // A version the folder lacks, or a path that only looks like one, is off the recording as usual.
        assertEquals(404, client.request(
                "GET", "/v2/deployments/game/stable/1.20.1-fabric/manifest.json", null, Map.of()).status());
        assertEquals(404, client.request(
                "GET", "/v2/deployments/game/stable/..%2F1.8.9-forge/manifest.json", null, Map.of()).status());
        assertEquals(List.of("GET /v2/deployments/game/stable/1.20.1-fabric/manifest.json",
                "GET /v2/deployments/game/stable/..%2F1.8.9-forge/manifest.json"), backend.unanswered());
    }

    @Test
    void logsInWithATestTokenForTheRecordingsUser() throws Exception {
        JsonObject serverId = json(client.request("GET", "/v2/minecraft/server-id", null, Map.of()));
        assertEquals(40, serverId.get("token").getAsString().length());

        JsonObject joined = json(client.request(
                "GET", "/v2/minecraft/has-joined/Player?token=" + serverId.get("token").getAsString(), null, Map.of()));
        assertEquals(Sanitizer.USER_ID, subject(joined.get("token").getAsString()));
        assertEquals(ReplayBackend.TOKEN_LIFETIME.toSeconds(), joined.get("expiresIn").getAsLong());

        JsonObject refreshed = json(client.request(
                "POST", "/v2/auth/refresh", "{\"refreshToken\":\"" + ReplayBackend.REFRESH_TOKEN + "\"}", Map.of()));
        assertEquals(Sanitizer.USER_ID, subject(refreshed.get("accessToken").getAsString()));
        assertEquals(Sanitizer.USER_ID, refreshed.getAsJsonObject("userId").get("value").getAsString());
        assertEquals(Sanitizer.USER_ID, subject(backend.accessToken()));
        assertTrue(backend.unanswered().isEmpty(), backend.unanswered().toString());
    }

    @Test
    void equippingChangesTheLoadoutAndTellsTheWebsocket() throws Exception {
        DawnLikeClient.Session ws = client.websocket("/v2/ws", AUTHORIZED);
        JsonObject welcome = JsonParser.parseString(ws.next()).getAsJsonObject();
        assertEquals("welcome", welcome.get("type").getAsString());
        assertEquals(30_000, welcome.get("heartbeat_interval_ms").getAsInt());
        assertFalse(welcome.get("connection_id").getAsString().equals("x"));

        ws.send("{\"type\":\"subscribe\",\"channel\":\"cosmetics.loadout\",\"id\":\"cosmetics.loadout\"}");
        JsonObject subscribed = JsonParser.parseString(ws.next()).getAsJsonObject();
        assertEquals("subscribed", subscribed.get("type").getAsString());
        assertEquals("cosmetics.loadout", subscribed.get("id").getAsString());
        // As recorded: the backend refused this one.
        ws.send("{\"type\":\"subscribe\",\"channel\":\"presence\",\"id\":\"p1\"}");
        JsonObject refused = JsonParser.parseString(ws.next()).getAsJsonObject();
        assertEquals("PERMISSION_DENIED", refused.get("code").getAsString());
        assertEquals("p1", refused.get("id").getAsString());

        JsonObject before = json(client.request("GET", "/v2/cosmetics/equipped", null, AUTHORIZED))
                .getAsJsonObject("equipped");
        assertEquals("bunnyEars", hat(before));
        assertEquals("3", before.get("loadoutRevision").getAsString());

        List<String> changes = new CopyOnWriteArrayList<>();
        backend.onChange(changes::add);
        DawnLikeClient.Response put = client.request("PUT", "/v2/cosmetics/equipped",
                "{\"slots\":{\"COSMETIC_TYPE_HAT\":{\"value\":\"wizardHat\"}}}", AUTHORIZED);
        assertEquals(200, put.status());
        assertEquals("wizardHat", hat(json(put).getAsJsonObject("equipped")));
        assertEquals(List.of("PUT /v2/cosmetics/equipped"), changes);

        JsonObject event = JsonParser.parseString(ws.next()).getAsJsonObject();
        assertEquals("cosmetics.loadout.changed", event.get("event_type").getAsString());
        assertEquals("4", event.getAsJsonObject("payload").get("loadout_revision").getAsString());
        assertEquals(Sanitizer.USER_ID, event.getAsJsonObject("payload").get("user_id").getAsString());

        JsonObject after = json(client.request("GET", "/v2/cosmetics/equipped", null, AUTHORIZED))
                .getAsJsonObject("equipped");
        assertEquals("wizardHat", hat(after));
        assertEquals("4", after.get("loadoutRevision").getAsString());

        // Unequipping everything is an empty slots object.
        client.request("PUT", "/v2/cosmetics/equipped", "{\"slots\":{}}", AUTHORIZED);
        assertEquals(new JsonObject(), json(client.request("GET", "/v2/cosmetics/equipped", null, AUTHORIZED))
                .getAsJsonObject("equipped").getAsJsonObject("slots"));
        ws.close();
    }

    @Test
    void refusesALoadoutWithoutSlots() throws Exception {
        assertEquals(400, client.request("PUT", "/v2/cosmetics/equipped", "{}", AUTHORIZED).status());
    }

    private static JsonObject json(DawnLikeClient.Response response) {
        assertEquals(200, response.status(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static String hat(JsonObject equipped) {
        return equipped.getAsJsonObject("slots").getAsJsonObject("COSMETIC_TYPE_HAT").get("value").getAsString();
    }

    private static String subject(String jwt) {
        String[] parts = jwt.split("\\.");
        assertEquals(3, parts.length, jwt);
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        return JsonParser.parseString(payload).getAsJsonObject().get("sub").getAsString();
    }
}
