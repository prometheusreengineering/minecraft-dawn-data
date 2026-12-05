package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Keeps credentials out of a recording. Headers are never recorded at all (that's where the bearer token goes); this
 * covers what's left: the login endpoints' bodies, token-named fields and query parameters, and anything shaped like a
 * JWT. It's the first line only: the published recording is also cut down to an allowlist before it leaves the job.
 */
final class Redaction {
    static final String REDACTED = "<redacted>";

    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*");

    // Compared without case, '_' or '-'. Pagination tokens (page_token, next_page_token) aren't here: replay needs them.
    private static final Set<String> SECRET_KEYS = Set.of(
            "token",
            "accesstoken",
            "refreshtoken",
            "idtoken",
            "sessiontoken",
            "jwt",
            "authorization",
            "password",
            "secret",
            "apikey");

    // Dawn's login: server-id and has-joined carry the Mojang server hash, the username and the issued tokens, and
    // refresh carries tokens both ways. The replay never needs them, because a replayed game gets DAWN_ACCESS_TOKEN.
    private static final String[] LOGIN_PATHS = {"/auth/", "/minecraft/server-id", "/minecraft/has-joined"};

    private Redaction() {}

    static boolean isLogin(String path) {
        String bare = withoutQuery(path);
        for (String login : LOGIN_PATHS) {
            if (bare.contains(login)) {
                return true;
            }
        }
        return false;
    }

    /** The path to record: a login path without its query and arguments; any other with secret parameters redacted. */
    static String path(String path) {
        if (isLogin(path)) {
            String bare = withoutQuery(path);
            int hasJoined = bare.indexOf("/minecraft/has-joined");
            return hasJoined >= 0 ? bare.substring(0, hasJoined) + "/minecraft/has-joined/" + REDACTED : bare;
        }
        int query = path.indexOf('?');
        if (query < 0) {
            return text(path);
        }
        StringBuilder out = new StringBuilder(text(path.substring(0, query))).append('?');
        String[] parameters = path.substring(query + 1).split("&", -1);
        for (int i = 0; i < parameters.length; i++) {
            if (i > 0) {
                out.append('&');
            }
            String parameter = parameters[i];
            int equals = parameter.indexOf('=');
            String name = equals < 0 ? parameter : parameter.substring(0, equals);
            out.append(equals >= 0 && isSecret(name) ? name + "=" + REDACTED : text(parameter));
        }
        return out.toString();
    }

    /** A copy of {@code element} with secret fields and JWT-shaped strings redacted. */
    static JsonElement json(JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return element;
        }
        if (element.isJsonObject()) {
            JsonObject out = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                JsonElement value = entry.getValue();
                boolean secret = isSecret(entry.getKey()) && value.isJsonPrimitive();
                out.add(entry.getKey(), secret ? new JsonPrimitive(REDACTED) : json(value));
            }
            return out;
        }
        if (element.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement item : element.getAsJsonArray()) {
                out.add(json(item));
            }
            return out;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        return primitive.isString() ? new JsonPrimitive(text(primitive.getAsString())) : primitive;
    }

    static String text(String text) {
        return JWT.matcher(text).replaceAll(REDACTED);
    }

    private static boolean isSecret(String key) {
        return SECRET_KEYS.contains(key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", ""));
    }

    private static String withoutQuery(String path) {
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }
}
