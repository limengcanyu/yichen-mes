-- ============================================
-- V37: MRP 落单批次（M24-C）
-- 一次「把净需求变成工单草稿 + 请购单」= 一条批次记录；doc_no 同时作为 ERP 幂等键
-- 不做明细表：落单明细落 payload_json，工单侧用 source_type='MRP' + source_order_no 反查
-- ============================================

CREATE TABLE mrp_release (
    id               BIGINT PRIMARY KEY,
    tenant_id        BIGINT NOT NULL DEFAULT 0,
    doc_no           VARCHAR(32),
    version          INT DEFAULT 0,
    status           VARCHAR(16) DEFAULT 'PENDING',   -- PENDING / SUCCESS / PARTIAL / FAILED
    from_date        DATE,
    to_date          DATE,
    snapshot_hash    VARCHAR(64),
    make_count       INT DEFAULT 0,
    buy_count        INT DEFAULT 0,
    make_qty         DECIMAL(18,4) DEFAULT 0,
    buy_qty          DECIMAL(18,4) DEFAULT 0,
    work_order_nos   VARCHAR(1000),
    requisition_no   VARCHAR(32),
    payload_json     TEXT,
    error_msg        VARCHAR(500),
    created_by       BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by       BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted          BOOLEAN DEFAULT FALSE,
    remark           VARCHAR(500)
);
CREATE UNIQUE INDEX uk_mrp_release_doc_no ON mrp_release (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_mrp_release_created ON mrp_release (tenant_id, created_time);
CREATE INDEX idx_mrp_release_hash ON mrp_release (tenant_id, snapshot_hash);

COMMENT ON TABLE mrp_release IS 'MRP 落单批次：净需求 → 工单草稿 + 请购单';
COMMENT ON COLUMN mrp_release.doc_no IS 'MES 批次号 MR<yyyyMMdd><4位>，同时是 ERP 请购单幂等键（前缀 MES-）';
COMMENT ON COLUMN mrp_release.snapshot_hash IS '净需求快照指纹：按物料排序的 materialId|netQty|earliestDate 的 SHA256 前 32 位';
COMMENT ON COLUMN mrp_release.status IS 'PENDING 执行中 / SUCCESS 全部成功 / PARTIAL 部分行跳过 / FAILED 失败（可用同批次号重试）';
COMMENT ON COLUMN mrp_release.work_order_nos IS '生成的工单号逗号串';
COMMENT ON COLUMN mrp_release.requisition_no IS 'ERP 请购单号 PR...';
COMMENT ON COLUMN mrp_release.payload_json IS '落单结果快照（成功行/跳过行/工单号），页面与追溯用';
