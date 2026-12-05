package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/**
 * How a body goes into a recording line: {@code <name>} as JSON when it is JSON, {@code <name>Text} when it's other
 * text, {@code <name>Base64} otherwise; nothing when it's empty. JSON and text are redacted ({@link Redaction}).
 */
final class Bodies {
    private Bodies() {}

    static void put(JsonObject line, String name, byte[] body, String contentEncoding) {
        if (body == null || body.length == 0) {
            return;
        }
        byte[] plain = decode(body, contentEncoding);
        String text = utf8(plain);
        if (text == null) {
            line.addProperty(name + "Base64", Base64.getEncoder().encodeToString(plain));
            return;
        }
        JsonElement json = json(text);
        if (json != null) {
            line.add(name, Redaction.json(json));
        } else {
            line.addProperty(name + "Text", Redaction.text(text));
        }
    }

    static JsonElement json(String text) {
        String trimmed = text.trim();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return null;
        }
        try {
            return JsonParser.parseString(trimmed);
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static byte[] decode(byte[] body, String contentEncoding) {
        if (contentEncoding == null || !contentEncoding.toLowerCase(Locale.ROOT).contains("gzip")) {
            return body;
        }
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("a gzip body that doesn't decode", e);
        }
    }

    private static String utf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
