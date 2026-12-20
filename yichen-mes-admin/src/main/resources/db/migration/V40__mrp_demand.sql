-- ============================================
-- V40: MRP 需求池（预测 / 独立需求）
-- 设计见 docs/mrp-forecast-demand-design.md
--
-- 预测与独立需求同表，靠 demand_type 区分；只有 ACTIVE 进 MRP 计算。
-- 销售订单对预测的冲销「计算时实时做、不落库」，所以这里没有 consumed_qty 之类的列。
-- material_id 存 ERP 物料 id（= md_material.erp_material_id），与 BOM/工单同一口径。
-- ============================================

CREATE TABLE mrp_demand (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32) NOT NULL,                            -- FC/IR + yyyyMMdd + '-' + 流水
    demand_type  VARCHAR(20) NOT NULL,                            -- FORECAST / INDEPENDENT
    material_id  BIGINT NOT NULL,                                 -- ERP 物料 id
    demand_date  DATE NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL,
    status       VARCHAR(20) NOT NULL DEFAULT 'DRAFT',            -- DRAFT / ACTIVE / CANCELLED
    version      INT NOT NULL DEFAULT 0,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN NOT NULL DEFAULT FALSE,
    remark       VARCHAR(255),
    external_no  VARCHAR(64)                                      -- 预留：SAP PIR 号等外部单号
);

-- 唯一索引不含 deleted：删掉的单号不能复用（否则日志/报表里的旧单号指向新单）
CREATE UNIQUE INDEX uk_mrp_demand_doc_no ON mrp_demand (tenant_id, doc_no);
-- 计算取数：按类型 + 状态 + 日期区间
CREATE INDEX idx_mrp_demand_lookup ON mrp_demand (tenant_id, demand_type, status, demand_date);

COMMENT ON TABLE mrp_demand IS 'MRP 需求池：计划独立需求（预测）与独立需求，ACTIVE 才进 MRP';
COMMENT ON COLUMN mrp_demand.demand_type IS 'FORECAST = 预测（会被销售订单冲销）/ INDEPENDENT = 独立需求（不冲销）';
COMMENT ON COLUMN mrp_demand.material_id IS 'ERP 物料 id（= md_material.erp_material_id）';
