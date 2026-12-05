package ing.prometheusreengineer.minecraft.dawn.replay;

import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Run by {@link AgentEndToEndTest} in a JVM started with the agent, as Verity starts the game: makes the calls Dawn and
 * the patch make, by host name and with the JDK's default trust, and prints what came back.
 */
public final class AgentProbe {
    public static void main(String[] args) throws Exception {
        // As Fabric's Knot does before the game's first lookup: a context class loader that finds the agent's service
        // file through its parent but can't load the agent's classes.
        Thread.currentThread().setContextClassLoader(new ClassLoader(AgentProbe.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("ing.prometheusreengineer.minecraft.dawn.replay.agent.")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        });
        int port = Integer.parseInt(args[0]);
        String authorization = "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c2ln";

        // The patch's proxy and Dawn's login: HttpURLConnection.
        HttpURLConnection connection =
                (HttpURLConnection) new URL("https://api.dawn.gg:" + port + "/v2/profile/me").openConnection();
        connection.setRequestProperty("Authorization", authorization);
        System.out.println("REST " + connection.getResponseCode() + " "
                + new String(connection.getInputStream().readAllBytes(), StandardCharsets.UTF_8));

        // Dawn's websocket: Netty with the default TrustManagerFactory.
        try (DawnLikeClient client = DawnLikeClient.asDawn(port)) {
            DawnLikeClient.Session session = client.websocket("/v2/ws", Map.of("Authorization", authorization));
            System.out.println("WS " + session.next());
            session.close();
        }
    }
}
