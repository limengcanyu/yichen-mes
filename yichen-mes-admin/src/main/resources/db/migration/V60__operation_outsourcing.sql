-- ============================================
-- M118 委外工序：工序主数据与工单工序任务补「委外」五列（V60）
--
-- 委外是「这道工序谁做」：工序主数据上标记 + 供应商 + 加工费单价 + 外协提前期。
-- 工单下达时把五列快照到 wo_operation_task：主数据后来改了不影响在制工单。
-- 供应商不落镜像表（ERP 是主数据源），只存 id + 名字冗余。
-- ============================================

ALTER TABLE base_operation ADD COLUMN is_outsourced            BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE base_operation ADD COLUMN subcontract_supplier_id  BIGINT;
ALTER TABLE base_operation ADD COLUMN subcontract_supplier_name VARCHAR(128);
ALTER TABLE base_operation ADD COLUMN subcontract_price         DECIMAL(18,4) NOT NULL DEFAULT 0;
ALTER TABLE base_operation ADD COLUMN subcontract_lead_days     INTEGER NOT NULL DEFAULT 0;

COMMENT ON COLUMN base_operation.is_outsourced IS '是否委外加工（外协厂执行本工序）';
COMMENT ON COLUMN base_operation.subcontract_supplier_id IS '外协供应商 id（ERP base_supplier.id，不落镜像）';
COMMENT ON COLUMN base_operation.subcontract_supplier_name IS '外协供应商名称（冗余，仅展示）';
COMMENT ON COLUMN base_operation.subcontract_price IS '加工费单价（元/件，不含税），0=未定价';
COMMENT ON COLUMN base_operation.subcontract_lead_days IS '外协提前期（天），0=不按提前期提示';

ALTER TABLE wo_operation_task ADD COLUMN is_outsourced            BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE wo_operation_task ADD COLUMN subcontract_supplier_id  BIGINT;
ALTER TABLE wo_operation_task ADD COLUMN subcontract_supplier_name VARCHAR(128);
ALTER TABLE wo_operation_task ADD COLUMN subcontract_price         DECIMAL(18,4) NOT NULL DEFAULT 0;
ALTER TABLE wo_operation_task ADD COLUMN subcontract_lead_days     INTEGER NOT NULL DEFAULT 0;

COMMENT ON COLUMN wo_operation_task.is_outsourced IS '下达快照：本工序是否委外（之后改工序主数据不影响在制工单）';
COMMENT ON COLUMN wo_operation_task.subcontract_supplier_id IS '下达快照：外协供应商 id';
COMMENT ON COLUMN wo_operation_task.subcontract_supplier_name IS '下达快照：外协供应商名称';
COMMENT ON COLUMN wo_operation_task.subcontract_price IS '下达快照：加工费单价（元/件）';
COMMENT ON COLUMN wo_operation_task.subcontract_lead_days IS '下达快照：外协提前期（天）';

CREATE INDEX idx_wo_operation_task_outsourced ON wo_operation_task (work_order_id, is_outsourced);
