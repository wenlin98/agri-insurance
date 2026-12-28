-- Run after insurance_order.order_uuid is available. Keep max_allowed_packet
-- above the largest accepted request body plus statement overhead.
CREATE TABLE replay_trace (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    app_id VARCHAR(128) NOT NULL,
    trace_id VARCHAR(36) NOT NULL,
    order_id BIGINT NOT NULL,
    chunk_count INT NOT NULL DEFAULT 0,
    last_chunk_id BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_replay_trace UNIQUE (app_id, trace_id),
    CONSTRAINT fk_replay_order FOREIGN KEY (order_id) REFERENCES insurance_order(id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
CREATE INDEX ix_replay_orders ON replay_trace(app_id, order_id, last_chunk_id);

CREATE TABLE replay_chunk (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    trace_pk BIGINT NOT NULL,
    segment_no INT NOT NULL,
    seq_no INT NOT NULL,
    content_type VARCHAR(64) NOT NULL,
    sha256 CHAR(64) NOT NULL,
    byte_count INT NOT NULL,
    body MEDIUMBLOB NOT NULL,
    received_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT uq_replay_chunk UNIQUE (trace_pk, segment_no, seq_no),
    CONSTRAINT fk_replay_trace FOREIGN KEY (trace_pk) REFERENCES replay_trace(id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
CREATE INDEX ix_replay_page ON replay_chunk(trace_pk, id);
