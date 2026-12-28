package cn.insurance.portal.replay;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ReplayDecoderTest {
    private static final String APP = "test-h5";
    private static final String ORDER = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    private static final String TRACE = "bbbbbbbb-bbbb-4bbb-9bbb-bbbbbbbbbbbb";
    private static final String JSON = "application/json";
    private static final String GZIP = "application/gzip";
    private static final String PACKET = """
            {"v":1,"appId":"test-h5","orderId":"%s","traceId":"%s","segment":1,"seq":2,
             "firstEventSeq":3,"sdkVersion":"0.3.0","rrwebVersion":"2.4.2","configVersion":"v1",
             "events":[{"timestamp":1800000000000,"type":5,"data":{"tag":"visit",
             "payload":{"orderId":"%s","node":"apply","visitSeq":1}}}],"segmentEnd":null}
            """.formatted(ORDER, TRACE, ORDER);
    private final ReplayDecoder decoder = new ReplayDecoder(new ObjectMapper());

    private static MockHttpServletRequest request(String type, byte[] body) {
        var request = new MockHttpServletRequest();
        request.setContentType(type);
        request.setContent(body);
        return request;
    }

    private static byte[] gzip(byte[] input) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var compressed = new GZIPOutputStream(bytes)) {
            compressed.write(input);
        }
        return bytes.toByteArray();
    }

    private void rejects(HttpStatus expected, MockHttpServletRequest request) {
        var e = assertThrows(ResponseStatusException.class, () -> decoder.decode(request, APP));
        assertEquals(expected, e.getStatusCode());
    }

    @Test
    void preservesWireBodyAndHashesOriginalUtf8ForBothEncodings() throws Exception {
        byte[] raw = PACKET.getBytes(UTF_8);
        byte[] compressed = gzip(raw);
        var plain = decoder.decode(request(JSON + ";charset=UTF-8", raw), APP);
        var zipped = decoder.decode(request(GZIP, compressed), APP);
        assertArrayEquals(raw, plain.body());
        assertArrayEquals(compressed, zipped.body());
        assertEquals(JSON, plain.contentType());
        assertEquals(GZIP, zipped.contentType());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)), plain.sha256());
        assertEquals(plain.sha256(), zipped.sha256());
        assertEquals(ORDER, plain.orderId());
        assertEquals(TRACE, plain.traceId());
        assertEquals(1, plain.segment());
        assertEquals(2, plain.seq());
    }

    @Test
    void acceptsAnEmptyFinalBatchOnlyWithValidEndMetadata() {
        String empty = PACKET.substring(0, PACKET.indexOf("\"events\"")) + "\"events\":[],\"segmentEnd\":";
        String end = empty + "{\"reason\":\"pagehide\",\"atMs\":1800000000000,\"droppedEvents\":0}}";
        assertEquals(ORDER, decoder.decode(request(JSON, end.getBytes(UTF_8)), APP).orderId());
        rejects(HttpStatus.BAD_REQUEST, request(JSON, (empty + "null}").getBytes(UTF_8)));
        rejects(HttpStatus.BAD_REQUEST, request(JSON, end.replace("pagehide", "other").getBytes(UTF_8)));
    }

    @Test
    void rejectsAmbiguousIdentityInvalidSequencesAndMismatchedVisitOrders() {
        String wrongVisit = PACKET.replaceFirst(ORDER, TRACE);
        for (String invalid : new String[]{
                "", "{}", PACKET + "{}", PACKET.replace(APP, "other"),
                PACKET.replace("\"v\":1", "\"v\":1,\"v\":1"),
                PACKET.replace("\"v\":1", "\"v\":\"1\""),
                PACKET.replace(TRACE, "not-a-uuid"), PACKET.replace(ORDER, "42"),
                PACKET.replace("4aaa", "1aaa"), wrongVisit, wrongVisit.replace("visit", "url-update"),
                PACKET.replace("\"segment\":1", "\"segment\":-1"),
                PACKET.replace("\"seq\":2", "\"seq\":4294967296"),
                PACKET.replace("\"seq\":2", "\"seq\":1.5"),
                PACKET.replace("1800000000000", "9007199254740992")
        }) {
            rejects(HttpStatus.BAD_REQUEST, request(JSON, invalid.getBytes(UTF_8)));
        }
    }

    @Test
    void rejectsMalformedBytesAndUnsupportedEncodings() {
        byte[] raw = PACKET.getBytes(UTF_8);
        rejects(HttpStatus.BAD_REQUEST, request(GZIP, raw));
        var encoded = request(JSON, raw);
        encoded.addHeader("Content-Encoding", "gzip");
        rejects(HttpStatus.UNSUPPORTED_MEDIA_TYPE, encoded);
        rejects(HttpStatus.UNSUPPORTED_MEDIA_TYPE, request("text/plain", raw));
        rejects(HttpStatus.UNSUPPORTED_MEDIA_TYPE, request(JSON + ";charset=UTF-16", raw));
        raw[PACKET.indexOf("apply")] = (byte) 0xff;
        rejects(HttpStatus.BAD_REQUEST, request(JSON, raw));
    }

    @Test
    void boundsBothIncomingAndDecompressedBytes() throws IOException {
        byte[] large = new byte[8 * 1024 * 1024 + 1];
        rejects(HttpStatus.PAYLOAD_TOO_LARGE, request(JSON, large));
        rejects(HttpStatus.PAYLOAD_TOO_LARGE, request(GZIP, gzip(large)));
    }
}
