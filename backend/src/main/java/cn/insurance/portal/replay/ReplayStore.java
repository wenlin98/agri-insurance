package cn.insurance.portal.replay;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Immutable SDK request bodies. Only the single-chunk read loads the BLOB. */
@Repository
public class ReplayStore {
    public record Chunk(String appId, String orderId, String traceId, int segment, int seq,
                        String contentType, String sha256, byte[] body) {}
    public record OrderSummary(String orderId, String product, String policyNo, int count, long version) {}
    public record OrderDetail(String appId, String orderId, String product, String policyNo, List<Trace> traces) {}
    public record Trace(String traceId, long version, int count) {}
    public record ChunkPage(List<ChunkInfo> chunks, Long nextAfter) {}
    public record ChunkInfo(long id, int segment, int seq, int bytes, String contentType, String sha256) {}
    public record RawChunk(String contentType, byte[] body) {}

    private final JdbcTemplate db;

    public ReplayStore(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional
    public void save(long internalOrderId, Chunk chunk) {
        // The first writer binds the order. Serialize only writers to this trace,
        // before allocating chunk IDs, so an older ID cannot commit after a newer one.
        db.update("""
                INSERT INTO replay_trace (app_id, trace_id, order_id) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE trace_id = trace_id
                """, chunk.appId(), chunk.traceId(), internalOrderId);
        var traces = db.queryForList("""
                SELECT t.id FROM replay_trace t
                WHERE t.app_id = ? AND t.trace_id = ? AND t.order_id = ?
                  AND EXISTS (SELECT 1 FROM insurance_order o WHERE o.id = t.order_id AND o.order_uuid = ?)
                FOR UPDATE
                """, Long.class, chunk.appId(), chunk.traceId(), internalOrderId, chunk.orderId());
        if (traces.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "回溯 ID 已绑定其他订单");
        long tracePk = traces.getFirst();

        // Compare the decoded bytes so the same event batch can be retried as JSON or Gzip.
        var stored = db.queryForList("""
                SELECT sha256 FROM replay_chunk WHERE trace_pk = ? AND segment_no = ? AND seq_no = ?
                """, String.class, tracePk, chunk.segment(), chunk.seq());
        if (!stored.isEmpty()) {
            if (stored.getFirst().equals(chunk.sha256())) return;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "同一分片序号的内容不一致");
        }

        var keys = new GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO replay_chunk
                        (trace_pk, segment_no, seq_no, content_type, sha256, byte_count, body)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, new String[]{"id"});
            statement.setLong(1, tracePk);
            statement.setInt(2, chunk.segment());
            statement.setInt(3, chunk.seq());
            statement.setString(4, chunk.contentType());
            statement.setString(5, chunk.sha256());
            statement.setInt(6, chunk.body().length);
            statement.setBytes(7, chunk.body());
            return statement;
        }, keys);
        long id = Objects.requireNonNull(keys.getKey()).longValue();
        db.update("""
                UPDATE replay_trace SET last_chunk_id = ?, chunk_count = chunk_count + 1 WHERE id = ?
                """, id, tracePk);
    }

    public List<OrderSummary> recent(String appId, int limit) {
        return db.query("""
                SELECT o.order_uuid, p.name, pol.policy_no, r.trace_count, r.last_id
                FROM (
                    SELECT order_id, COUNT(*) AS trace_count, MAX(last_chunk_id) AS last_id
                    FROM replay_trace WHERE app_id = ?
                    GROUP BY order_id ORDER BY last_id DESC LIMIT ?
                ) r
                JOIN insurance_order o ON o.id = r.order_id
                JOIN product p ON p.id = o.product_id
                LEFT JOIN policy pol ON pol.order_id = o.id
                ORDER BY r.last_id DESC
                """, (rs, i) -> new OrderSummary(rs.getString(1), rs.getString(2), rs.getString(3),
                                                 rs.getInt(4), rs.getLong(5)), appId, limit);
    }

    public OrderDetail detail(String appId, String orderId) {
        return db.query("""
                SELECT p.name, pol.policy_no, t.trace_id, t.last_chunk_id, t.chunk_count
                FROM insurance_order o
                JOIN product p ON p.id = o.product_id
                LEFT JOIN policy pol ON pol.order_id = o.id
                JOIN replay_trace t ON t.order_id = o.id
                WHERE t.app_id = ? AND o.order_uuid = ?
                ORDER BY t.id
                """, rs -> {
            if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            String product = rs.getString(1);
            String policyNo = rs.getString(2);
            var traces = new ArrayList<Trace>();
            do {
                traces.add(new Trace(rs.getString(3), rs.getLong(4), rs.getInt(5)));
            } while (rs.next());
            return new OrderDetail(appId, orderId, product, policyNo, List.copyOf(traces));
        }, appId, orderId);
    }

    public ChunkPage page(String appId, String orderId, String traceId, long after, long through, int limit) {
        // The same high-water mark is used for every page. Late delivery gets a higher
        // ID even if its SDK segment/sequence belongs at the start of the recording.
        var traces = db.queryForList("""
                SELECT t.id FROM replay_trace t JOIN insurance_order o ON o.id = t.order_id
                WHERE t.app_id = ? AND o.order_uuid = ? AND t.trace_id = ?
                """, Long.class, appId, orderId, traceId);
        if (traces.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var rows = db.query("""
                SELECT id, segment_no, seq_no, byte_count, content_type, sha256 FROM replay_chunk
                WHERE trace_pk = ? AND id > ? AND id <= ?
                ORDER BY id LIMIT ?
                """, (rs, i) -> new ChunkInfo(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                                              rs.getString(5), rs.getString(6)),
                traces.getFirst(), after, through, limit + 1);
        if (rows.size() <= limit) return new ChunkPage(rows, null);
        return new ChunkPage(rows.subList(0, limit), rows.get(limit - 1).id());
    }

    public RawChunk raw(String appId, String orderId, String traceId, long id) {
        var rows = db.query("""
                SELECT c.content_type, c.body FROM replay_chunk c
                JOIN replay_trace t ON t.id = c.trace_pk
                JOIN insurance_order o ON o.id = t.order_id
                WHERE t.app_id = ? AND o.order_uuid = ? AND t.trace_id = ? AND c.id = ?
                """, (rs, i) -> new RawChunk(rs.getString(1), rs.getBytes(2)), appId, orderId, traceId, id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return rows.getFirst();
    }
}
