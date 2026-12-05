package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

/**
 * Test access tokens: JWTs with {@code alg: none} and a placeholder signature. Dawn's client never checks a token's
 * signature, only reads its subject as the user's id, so a replayed game accepts one; the real backend never would.
 */
final class Tokens {
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

    private Tokens() {}

    static String jwt(String subject, Duration lifetime) {
        JsonObject header = new JsonObject();
        header.addProperty("alg", "none");
        header.addProperty("typ", "JWT");
        long now = Instant.now().getEpochSecond();
        JsonObject payload = new JsonObject();
        payload.addProperty("sub", subject);
        payload.addProperty("iss", "prometheus-replay");
        payload.addProperty("iat", now);
        payload.addProperty("exp", now + lifetime.toSeconds());
        // Not empty: some clients split on '.' and want three parts.
        return encode(header) + "." + encode(payload) + "." + BASE64URL.encodeToString(
                "replay".getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(JsonObject part) {
        return BASE64URL.encodeToString(Recording.GSON.toJson(part).getBytes(StandardCharsets.UTF_8));
    }
}
