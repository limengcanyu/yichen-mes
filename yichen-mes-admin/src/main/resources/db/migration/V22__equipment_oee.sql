-- M9-B 设备实时 OEE：设备状态区间（采集 STATE 信号驱动）
-- 对标 ISO 22400：可用性用真实运行/停机时间，不看工单时间窗

CREATE TABLE IF NOT EXISTS dev_state_span (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32),
    status VARCHAR(16),
    version INT DEFAULT 0,
    equipment_id BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    start_time TIMESTAMP NOT NULL,
    end_time TIMESTAMP,
    source VARCHAR(16) DEFAULT 'SIGNAL',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

COMMENT ON TABLE dev_state_span IS '设备状态区间：状态变化即关闭旧区间、开新区间，end_time 为空表示仍在进行';
COMMENT ON COLUMN dev_state_span.state IS 'RUNNING / IDLE / DOWN';
COMMENT ON COLUMN dev_state_span.source IS 'SIGNAL=采集上报 / MANUAL=人工补录（预留）';

CREATE INDEX IF NOT EXISTS idx_dev_state_span_eq ON dev_state_span (tenant_id, equipment_id, start_time DESC);

-- 同一设备同一时刻只能有一条开区间（部分唯一索引，PG 支持；H2 测试库用普通索引代替）
CREATE UNIQUE INDEX IF NOT EXISTS uk_dev_state_span_open
    ON dev_state_span (tenant_id, equipment_id) WHERE end_time IS NULL;
