package cn.insurance.portal.replay;

import cn.insurance.portal.PortalController;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:replay_api;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "app.demo-enabled=true", "app.replay.enabled=true",
        "app.replay.app-id=replay-test", "app.replay.origin=https://test.invalid",
        "app.replay.reader-token=unit-test-placeholder-only-00000000"
})
@AutoConfigureMockMvc
class ReplayApiTest {
    private static final String SITE = "https://test.invalid";
    private static final String WRITE = "/v1/replay/chunks";
    private static final String ORDERS = "/api/v1/replay/orders";
    private static final String READER = "Bearer unit-test-placeholder-only-00000000";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PortalController portal;
    private final MockHttpSession session = new MockHttpSession();

    private String order() {
        var created = portal.create(Map.of("productId", "1", "typeId", "1", "planId", "1",
                "requestId", UUID.randomUUID().toString(), "mode", "manual", "customerType", "PERSON",
                "name", "Test", "certificateNo", "TEST", "mobile", "10000000000"), session);
        return created.get("orderId").toString();
    }

    private static byte[] packet(String order, String trace, int seq) {
        return """
                {"v":1,"appId":"replay-test","orderId":"%s","traceId":"%s","segment":0,"seq":%d,
                 "firstEventSeq":%d,"sdkVersion":"0.3.0","rrwebVersion":"2.4.2","configVersion":"test",
                 "events":[{"type":3,"timestamp":100,"data":{"source":5}}],"segmentEnd":null}
                """.formatted(order, trace, seq, seq).getBytes(UTF_8);
    }

    private ResultActions send(byte[] body, String type) throws Exception {
        return mvc.perform(post(WRITE).session(session).header("Origin", SITE).contentType(type).content(body));
    }

    private ResultActions read(String path) throws Exception {
        return mvc.perform(get(ORDERS + path).header("Authorization", READER))
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    private JsonNode data(String path) throws Exception {
        return json.readTree(read(path).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    @Test void sessionAndServiceAccessAreSeparate() throws Exception {
        var id = order();
        var body = packet(id, UUID.randomUUID().toString(), 0);
        mvc.perform(post(WRITE).header("Origin", SITE).contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(WRITE).session(session).header("Origin", "https://other.invalid")
                .contentType("application/json").content(body)).andExpect(status().isForbidden());
        mvc.perform(post(WRITE).session(new MockHttpSession()).header("Origin", SITE)
                .header("Authorization", READER).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(get(ORDERS).session(session)).andExpect(status().isUnauthorized());
        mvc.perform(get(ORDERS + "/" + id).header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        read("/" + id).andExpect(status().isNotFound());
        read("?limit=101").andExpect(status().isBadRequest());
        read("/not-a-uuid").andExpect(status().isBadRequest());
    }

    @Test void immutableRawBytesDeduplicationAndOwnership() throws Exception {
        String id = order(), other = order(), trace = UUID.randomUUID().toString();
        byte[] plain = packet(id, trace, 0);
        var buffer = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(buffer)) { gzip.write(plain); }
        send(buffer.toByteArray(), "application/gzip").andExpect(status().isNoContent());
        send(plain, "application/json").andExpect(status().isNoContent());
        send((new String(plain, UTF_8) + " ").getBytes(UTF_8), "application/json").andExpect(status().isConflict());
        send(packet(other, trace, 1), "application/json").andExpect(status().isConflict());
        var first = data("/" + id).path("traces").get(0);
        assertEquals(1, first.path("count").asInt());
        String path = "/" + id + "/traces/" + trace + "/chunks";
        var manifest = data(path + "?through=" + first.path("version").asLong());
        var item = manifest.path("chunks").get(0);
        assertEquals("application/gzip", item.path("contentType").asText());
        assertEquals(buffer.size(), item.path("bytes").asInt());
        String suffix = "/" + item.path("id").asLong();
        read(path + suffix).andExpect(status().isOk()).andExpect(content().contentType("application/gzip"))
                .andExpect(content().bytes(buffer.toByteArray()));
        read(path.replace(id, other) + suffix).andExpect(status().isNotFound());
        read(path.replace(trace, UUID.randomUUID().toString()) + suffix).andExpect(status().isNotFound());
        send(packet(id, UUID.randomUUID().toString(), 0), "application/json").andExpect(status().isNoContent());
        assertEquals(2, data("/" + id).path("traces").size());
        var orders = data("?limit=1");
        assertEquals(id, orders.get(0).path("orderId").asText());
        assertEquals(2, orders.get(0).path("count").asInt());
    }

    @Test void paginationHasAStableUpperBoundDuringLateArrival() throws Exception {
        String id = order(), trace = UUID.randomUUID().toString();
        String path = "/" + id + "/traces/" + trace + "/chunks";
        for (int seq : new int[]{2, 0})
            send(packet(id, trace, seq), "application/json").andExpect(status().isNoContent());
        long version = data("/" + id).path("traces").get(0).path("version").asLong();
        var first = data(path + "?limit=1&through=" + version);
        assertEquals(2, first.path("chunks").get(0).path("seq").asInt());
        long cursor = first.path("nextAfter").asLong();
        assertTrue(cursor > 0);
        send(packet(id, trace, 1), "application/json").andExpect(status().isNoContent());
        var last = data(path + "?limit=1&after=" + cursor + "&through=" + version);
        assertEquals(0, last.path("chunks").get(0).path("seq").asInt());
        assertTrue(last.path("nextAfter").isNull());
        long updated = data("/" + id).path("traces").get(0).path("version").asLong();
        assertTrue(updated > version);
        var extra = data(path + "?after=" + version + "&through=" + updated);
        assertEquals(1, extra.path("chunks").size());
        assertEquals(1, extra.path("chunks").get(0).path("seq").asInt());
        read(path + "?through=0").andExpect(status().isBadRequest());
    }

    @Test void concurrentRetriesAreOneChunk() throws Exception {
        String id = order(), trace = UUID.randomUUID().toString();
        byte[] body = packet(id, trace, 0);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var calls = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 4; i++) calls.add(pool.submit(() -> {
                start.await();
                return send(body, "application/json").andReturn().getResponse().getStatus();
            }));
            start.countDown();
            for (var call : calls) assertEquals(204, call.get());
        }
        assertEquals(1, data("/" + id).path("traces").get(0).path("count").asInt());
    }
}
