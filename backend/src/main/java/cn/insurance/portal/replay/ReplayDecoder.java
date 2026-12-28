package cn.insurance.portal.replay;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Validate v1 metadata without re-serializing the recording or logging form contents. */
@Component
public class ReplayDecoder {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Pattern UUID_V4 = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final Set<String> END_REASONS = Set.of(
            "pagehide", "scope_exit", "no_order", "order_changed", "capture_interrupted");
    private final ObjectReader reader;

    public ReplayDecoder(ObjectMapper mapper) {
        reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public ReplayStore.Chunk decode(HttpServletRequest request, String expectedAppId) {
        String type = contentType(request);
        if (request.getContentLengthLong() > MAX_BYTES) throw tooLarge();
        try {
            byte[] body = bounded(request.getInputStream());
            byte[] json = body;
            if ("application/gzip".equals(type)) {
                try (var gzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
                    json = bounded(gzip);
                }
            }

            // A strict UTF-8 reader prevents silent substitution and UTF-16 auto-detection.
            JsonNode p = reader.readTree(new InputStreamReader(
                    new ByteArrayInputStream(json), StandardCharsets.UTF_8.newDecoder()));
            require(p != null && p.isObject() && index(p.path("v")) == 1);
            require(text(p, "appId").equals(expectedAppId));
            String order = text(p, "orderId");
            String trace = text(p, "traceId");
            require(UUID_V4.matcher(order).matches() && UUID_V4.matcher(trace).matches());
            for (String field : new String[]{"sdkVersion", "rrwebVersion", "configVersion"}) text(p, field);
            int segment = index(p.path("segment"));
            int seq = index(p.path("seq"));
            require(unsigned(p.path("firstEventSeq")));
            validateEvents(p, order);
            // Retries may switch between gzip and JSON. Compare the original decompressed bytes.
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
            return new ReplayStore.Chunk(expectedAppId, order, trace, segment, seq, type, hash, body);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法解析回溯分片");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void validateEvents(JsonNode p, String orderId) {
        JsonNode end = p.path("segmentEnd");
        if (!end.isNull()) {
            require(END_REASONS.contains(text(end, "reason")) && unsigned(end.path("atMs"))
                    && unsigned(end.path("droppedEvents")));
        }
        JsonNode events = p.path("events");
        require(events.isArray() && (!events.isEmpty() || !end.isNull()));
        for (JsonNode event : events) {
            require(unsigned(event.path("timestamp")));
            if (index(event.path("type")) != 5) continue;
            JsonNode data = event.path("data");
            String tag = data.path("tag").textValue();
            if (!"visit".equals(tag) && !"url-update".equals(tag)) continue;
            JsonNode payload = data.path("payload");
            require(orderId.equals(payload.path("orderId").textValue()));
            JsonNode node = payload.path("node");
            require(node.isNull() || (node.isTextual() && !node.textValue().isBlank()));
        }
    }

    private static String contentType(HttpServletRequest request) {
        if (request.getContentType() == null) throw unsupported();
        String encoding = request.getHeader("Content-Encoding");
        if (encoding != null && !"identity".equalsIgnoreCase(encoding)) throw unsupported();
        try {
            MediaType media = MediaType.parseMediaType(request.getContentType());
            if (media.getCharset() != null && !StandardCharsets.UTF_8.equals(media.getCharset())) throw unsupported();
            if (MediaType.APPLICATION_JSON.equalsTypeAndSubtype(media)) return "application/json";
            if ("application".equals(media.getType()) && "gzip".equals(media.getSubtype())) return "application/gzip";
        } catch (IllegalArgumentException e) {
            throw unsupported();
        }
        throw unsupported();
    }

    private static byte[] bounded(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw tooLarge();
        return bytes;
    }

    private static String text(JsonNode parent, String key) {
        String value = parent.path(key).textValue();
        require(value != null && !value.isBlank());
        return value;
    }

    private static boolean unsigned(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong()
                && value.longValue() >= 0 && value.longValue() <= MAX_SAFE_INTEGER;
    }

    private static int index(JsonNode value) {
        require(unsigned(value) && value.canConvertToInt());
        return value.intValue();
    }

    private static void require(boolean valid) {
        if (!valid) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "回溯分片格式或归属不正确");
    }

    private static ResponseStatusException unsupported() {
        return new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "仅支持 JSON 或 Gzip 原包");
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "回溯分片超过大小限制");
    }
}
