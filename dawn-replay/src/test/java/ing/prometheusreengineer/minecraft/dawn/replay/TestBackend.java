package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;

/**
 * Stands in for api.dawn.gg, over plain HTTP: REST on one port, the websocket on another. It has a catalog of a hat and
 * an emote, the account owns both, and its loadout is kept: a PUT changes it, answers with the loadout sent, and pushes
 * {@code cosmetics.loadout.changed} to every websocket.
 */
final class TestBackend implements AutoCloseable {
    static final String HAS_JOINED_ANSWER = "{\"access_token\":\"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyIn0.c2ln\","
            + "\"refresh_token\":\"refresh-secret\",\"expires_in\":900}";

    static final String CATALOG = "{\"items\":[{\"id\":{\"value\":\"bunnyEars\"},\"type\":\"COSMETIC_TYPE_HAT\"},"
            + "{\"id\":{\"value\":\"wave\"},\"type\":\"COSMETIC_TYPE_EMOTE\"}]}";
    static final String OWNED = "{\"ownerships\":[{\"cosmeticId\":{\"value\":\"bunnyEars\"}},"
            + "{\"cosmeticId\":{\"value\":\"wave\"}}]}";

    final List<String> authorizations = new CopyOnWriteArrayList<>();
    /** The bodies of the loadout PUTs, in order. */
    final List<String> loadouts = new CopyOnWriteArrayList<>();
    private volatile String slots = "{}";
    private final HttpServer rest;
    private final Socket socket;

    TestBackend() throws IOException, InterruptedException {
        socket = new Socket();
        socket.setReuseAddr(true);
        socket.start();
        socket.started.await();
        rest = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        rest.createContext("/", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            String path = exchange.getRequestURI().getRawPath();
            byte[] request = exchange.getRequestBody().readAllBytes();
            String answer;
            int status = 200;
            if (path.equals("/v2/profile/me")) {
                answer = "{\"user\":{\"id\":\"9d4a4c5e-0000-0000-0000-000000000001\",\"username\":\"Tester\"}}";
            } else if (path.startsWith("/v2/minecraft/has-joined/")) {
                answer = HAS_JOINED_ANSWER;
            } else if (path.equals("/v2/cosmetics/catalog")) {
                answer = CATALOG;
            } else if (path.equals("/v2/cosmetics/owned")) {
                answer = OWNED;
            } else if (path.equals("/v2/cosmetics/equipped") && exchange.getRequestMethod().equals("PUT")) {
                answer = new String(request, StandardCharsets.UTF_8);
                loadouts.add(answer);
                JsonElement sent = JsonParser.parseString(answer).getAsJsonObject().get("slots");
                slots = sent == null ? "{}" : sent.toString();
                socket.broadcast("{\"type\":\"event\",\"channel\":\"cosmetics.loadout\","
                        + "\"event_type\":\"cosmetics.loadout.changed\",\"payload\":{\"kind\":\"changed\"}}");
            } else if (path.equals("/v2/cosmetics/equipped")) {
                answer = "{\"equipped\":{\"slots\":" + slots + "}}";
            } else {
                status = 404;
                answer = "{\"error\":\"not found\"}";
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        rest.start();
    }

    URI restBase() {
        return URI.create("http://127.0.0.1:" + rest.getAddress().getPort());
    }

    URI wsBase() {
        return URI.create("ws://127.0.0.1:" + socket.getPort());
    }

    @Override
    public void close() throws InterruptedException {
        rest.stop(0);
        socket.stop(1000);
    }

    /** Says hello on connect, echoes each message, and refuses a connection without a bearer token. */
    private final class Socket extends WebSocketServer {
        final java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);

        Socket() {
            super(new InetSocketAddress("127.0.0.1", 0));
        }

        @Override
        public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(WebSocket conn, Draft draft,
                ClientHandshake request) throws InvalidDataException {
            String authorization = request.getFieldValue("Authorization");
            authorizations.add(authorization);
            if (!authorization.startsWith("Bearer ")) {
                throw new InvalidDataException(CloseFrame.POLICY_VALIDATION, "no token");
            }
            return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request);
        }

        @Override
        public void onOpen(WebSocket conn, ClientHandshake handshake) {
            conn.send("{\"type\":\"hello\",\"session\":\"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyIn0.c2ln\"}");
        }

        @Override
        public void onMessage(WebSocket conn, String message) {
            JsonObject parsed = JsonParser.parseString(message).getAsJsonObject();
            if (parsed.has("type") && parsed.get("type").getAsString().equals("subscribe")) {
                String channel = parsed.get("channel").getAsString();
                conn.send("{\"type\":\"subscribed\",\"channel\":\"" + channel + "\",\"id\":\"" + channel + "\"}");
            } else {
                conn.send("{\"type\":\"echo\",\"of\":" + message + "}");
            }
        }

        @Override
        public void onClose(WebSocket conn, int code, String reason, boolean remote) {}

        @Override
        public void onError(WebSocket conn, Exception ex) {}

        @Override
        public void onStart() {
            started.countDown();
        }
    }
}
