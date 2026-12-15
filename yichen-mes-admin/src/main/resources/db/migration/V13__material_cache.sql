-- ============================================
-- V13: 物料主数据缓存（从 ERP 增量拉取，ERP 为唯一权威）
-- ============================================

CREATE TABLE md_material (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    erp_material_id BIGINT NOT NULL,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    category VARCHAR(64),
    unit VARCHAR(32),
    spec VARCHAR(255),
    purchase_price DECIMAL(18,4),
    sale_price DECIMAL(18,4),
    erp_updated_time TIMESTAMP,
    sync_time TIMESTAMP,
    doc_no VARCHAR(32),
    status VARCHAR(16),
    version INT DEFAULT 0,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

-- 同一租户下一个 ERP 物料只允许一条缓存
CREATE UNIQUE INDEX uk_md_material_erp ON md_material (tenant_id, erp_material_id) WHERE deleted = FALSE;
CREATE INDEX idx_md_material_code ON md_material (tenant_id, code);

COMMENT ON TABLE md_material IS '物料主数据缓存：ERP base_material 的只读快照，ERP 为唯一权威';
COMMENT ON COLUMN md_material.erp_material_id IS 'ERP 物料主键（base_material.id），MES 侧单据只引用此值';
COMMENT ON COLUMN md_material.erp_updated_time IS 'ERP 侧 updated_time，增量同步水位依据';
COMMENT ON COLUMN md_material.sync_time IS '本次写入 MES 的时间';
