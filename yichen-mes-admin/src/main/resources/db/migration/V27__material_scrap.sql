-- M20 生产报废单（料废报废）
-- 对标 SAP 551 报废 / 552 冲销、用友材料报废单：领出来的料坏了就记账为消耗，不回可用库存。
-- 注意：报废只写 SCRAP 谱系边，不动 tr_batch.remaining_qty（料在发料时已从批次扣走，
-- 再扣一次就是双扣，且批次已 CONSUMED 时会让"料废了却报不出废"）。
ALTER TABLE wo_material_issue_line ADD COLUMN IF NOT EXISTS scrapped_qty DECIMAL(18,4) DEFAULT 0;

CREATE TABLE IF NOT EXISTS wo_material_scrap (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    work_order_id BIGINT NOT NULL,
    work_order_doc_no VARCHAR(32),
    issue_id BIGINT NOT NULL,
    issue_doc_no VARCHAR(32),
    scrap_time TIMESTAMP,
    scrapped_by BIGINT,
    status VARCHAR(16) DEFAULT 'SCRAPPED',
    version INT DEFAULT 0,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_material_scrap_issue ON wo_material_scrap(issue_id) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_material_scrap_order ON wo_material_scrap(tenant_id, work_order_id) WHERE deleted = FALSE;

CREATE TABLE IF NOT EXISTS wo_material_scrap_line (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    scrap_id BIGINT NOT NULL,
    line_no INT NOT NULL,
    issue_line_id BIGINT NOT NULL,
    material_id BIGINT,
    material_code VARCHAR(64),
    batch_id BIGINT,
    batch_no VARCHAR(64),
    qty DECIMAL(18,4) NOT NULL,
    scrap_reason VARCHAR(32) DEFAULT 'OTHER',
    status VARCHAR(16) DEFAULT 'SCRAPPED',
    version INT DEFAULT 0,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_material_scrap_line_scrap ON wo_material_scrap_line(scrap_id) WHERE deleted = FALSE;
