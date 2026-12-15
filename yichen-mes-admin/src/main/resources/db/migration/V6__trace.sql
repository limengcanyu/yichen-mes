-- V6: 批次追溯闭环（批次台账 + 谱系 DAG）
-- 数量字段 DECIMAL(18,4)；不变量：0 ≤ remaining_qty ≤ qty

CREATE TABLE tr_batch (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT NOT NULL DEFAULT 0,
    doc_no          VARCHAR(32),
    version         INT DEFAULT 0,
    batch_no        VARCHAR(64) UNIQUE,
    material_id     BIGINT,
    material_code   VARCHAR(64),
    batch_type      VARCHAR(16) NOT NULL,
    qty             DECIMAL(18,4) NOT NULL,
    remaining_qty   DECIMAL(18,4) NOT NULL,
    supplier_id     BIGINT,
    source_order_no VARCHAR(64),
    work_order_id   BIGINT,
    expire_date     DATE,
    created_by      BIGINT,
    created_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN DEFAULT FALSE,
    remark          VARCHAR(500),
    status          VARCHAR(16) DEFAULT 'AVAILABLE'
);
CREATE INDEX idx_batch_material ON tr_batch (tenant_id, material_id);
CREATE INDEX idx_batch_order ON tr_batch (work_order_id);
COMMENT ON TABLE tr_batch IS '批次台账（来料/在制品/成品）';

CREATE TABLE tr_genealogy_edge (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT NOT NULL DEFAULT 0,
    doc_no            VARCHAR(32),
    version           INT DEFAULT 0,
    input_batch_id    BIGINT,
    output_batch_id   BIGINT,
    work_order_id     BIGINT,
    operation_task_id BIGINT,
    qty               DECIMAL(18,4),
    edge_type         VARCHAR(16),
    occurred_at       TIMESTAMP,
    created_by        BIGINT,
    created_time      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN DEFAULT FALSE,
    remark            VARCHAR(500),
    status            VARCHAR(16) DEFAULT 'ACTIVE'
);
CREATE INDEX idx_genealogy_input ON tr_genealogy_edge (input_batch_id);
CREATE INDEX idx_genealogy_output ON tr_genealogy_edge (output_batch_id);
COMMENT ON TABLE tr_genealogy_edge IS '谱系边（投入→产出 DAG）';
