package ing.prometheusreengineer.minecraft.dawn.replay;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;

/**
 * The real backend a recording is taken from: REST at {@code rest}, the websocket at {@code ws}, each followed by the
 * path the client asked for. This process doesn't run the agent, so it reaches the real hosts through real DNS and
 * checks their real certificates.
 */
record Upstream(URI rest, URI ws, HttpClient http) {
    static final Duration TIMEOUT = Duration.ofSeconds(15);

    // Not forwarded: hop-by-hop headers, the ones HttpClient sets itself, and Accept-Encoding, so bodies come back
    // readable for the recording.
    private static final Set<String> NOT_FORWARDED = Set.of(
            "host",
            "connection",
            "keep-alive",
            "proxy-connection",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "expect",
            "content-length",
            "accept-encoding");

    static Upstream of(URI base) {
        return of(base, websocketOf(base));
    }

    static Upstream of(URI rest, URI ws) {
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(TIMEOUT)
                .build();
        return new Upstream(trimSlash(rest), trimSlash(ws), http);
    }

    URI restUri(String path) {
        return URI.create(rest + path);
    }

    URI wsUri(String path) {
        return URI.create(ws + path);
    }

    static boolean forwards(String header, boolean websocket) {
        String name = header.toLowerCase(Locale.ROOT);
        return !NOT_FORWARDED.contains(name) && !(websocket && name.startsWith("sec-websocket-"));
    }

    private static URI websocketOf(URI base) {
        String scheme = "https".equalsIgnoreCase(base.getScheme()) ? "wss" : "ws";
        return URI.create(scheme + base.toString().substring(base.getScheme().length()));
    }

    private static URI trimSlash(URI uri) {
        String text = uri.toString();
        return text.endsWith("/") ? URI.create(text.substring(0, text.length() - 1)) : uri;
    }
}
