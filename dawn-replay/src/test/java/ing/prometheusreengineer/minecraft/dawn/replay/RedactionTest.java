package ing.prometheusreengineer.minecraft.dawn.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

class RedactionTest {
    private static final String JWT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyIn0.c2ln";

    @Test
    void loginPathsLoseTheirArguments() {
        assertTrue(Redaction.isLogin("/v2/auth/refresh"));
        assertTrue(Redaction.isLogin("/v2/minecraft/server-id"));
        assertTrue(Redaction.isLogin("/v2/minecraft/has-joined/Name?token=x"));
        assertFalse(Redaction.isLogin("/v2/cosmetics/owned?page_size=100"));
        assertEquals("/v2/minecraft/has-joined/<redacted>", Redaction.path("/v2/minecraft/has-joined/Name?token=x"));
        assertEquals("/v2/auth/refresh", Redaction.path("/v2/auth/refresh?x=1"));
    }

    @Test
    void secretParametersAreRedactedButPagingIsKept() {
        assertEquals("/v2/cosmetics/owned?page_size=100&page_token=abc&token=<redacted>&access_token=<redacted>",
                Redaction.path("/v2/cosmetics/owned?page_size=100&page_token=abc&token=t&access_token=a"));
        assertEquals("/v2/x?flag&q=<redacted>", Redaction.path("/v2/x?flag&q=" + JWT));
    }

    @Test
    void secretFieldsAndJwtsAreRedactedAnywhere() {
        String in = "{\"accessToken\":\"a\",\"refresh_token\":\"r\",\"nextPageToken\":\"p\","
                + "\"nested\":[{\"jwt\":\"j\",\"note\":\"see " + JWT + " here\"}],\"count\":3,\"token\":{\"kept\":1}}";
        String out = "{\"accessToken\":\"<redacted>\",\"refresh_token\":\"<redacted>\",\"nextPageToken\":\"p\","
                + "\"nested\":[{\"jwt\":\"<redacted>\",\"note\":\"see <redacted> here\"}],\"count\":3,"
                + "\"token\":{\"kept\":1}}";
        assertEquals(JsonParser.parseString(out), Redaction.json(JsonParser.parseString(in)));
    }
}
