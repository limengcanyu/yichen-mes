-- M7-D 补全：部分退料（按行退）
-- 对标 SAP 262 / Oracle Return to Inventory / 用友退料单：按领料行退数量，回补原批次并推 ERP 入库。
ALTER TABLE wo_material_issue_line ADD COLUMN IF NOT EXISTS returned_qty DECIMAL(18,4) DEFAULT 0;

CREATE TABLE IF NOT EXISTS wo_material_return (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    work_order_id BIGINT NOT NULL,
    work_order_doc_no VARCHAR(32),
    issue_id BIGINT NOT NULL,
    issue_doc_no VARCHAR(32),
    return_time TIMESTAMP,
    returned_by BIGINT,
    status VARCHAR(16) DEFAULT 'RETURNED',
    version INT DEFAULT 0,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_material_return_issue ON wo_material_return(issue_id) WHERE deleted = FALSE;

CREATE TABLE IF NOT EXISTS wo_material_return_line (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    return_id BIGINT NOT NULL,
    line_no INT NOT NULL,
    issue_line_id BIGINT NOT NULL,
    material_id BIGINT,
    material_code VARCHAR(64),
    batch_id BIGINT,
    batch_no VARCHAR(64),
    qty DECIMAL(18,4) NOT NULL,
    status VARCHAR(16) DEFAULT 'RETURNED',
    version INT DEFAULT 0,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_return_line_return ON wo_material_return_line(return_id) WHERE deleted = FALSE;
