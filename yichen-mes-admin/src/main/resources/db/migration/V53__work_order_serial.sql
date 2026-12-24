-- V53: M66 自制成品序列号采集（完工入库带号）
--
-- 背景：ERP M65 让序列号成为「qty 恒为 1 的批次桶」，但只有采购件有出生地。
-- 自制整机走 MES 完工 → WO_COMPLETED → ERP /open/v1/inventory/inbound（MES_IN），
-- 这条链路原先只有 productBatchNo。本迁移做两件事：
--   1) md_material 补 tracking 镜像（ERP base_material.tracking 的同步副本）
--   2) 建 wo_order_serial 申报留痕表（ERP 仍是序列号权威，本表只记「哪张工单报过哪些号」）
--
-- 设计见 docs/serial-production-design.md

-- 1) 物料镜像补 tracking：NONE / LOT / SERIAL，默认 NONE（与 ERP 一致）
ALTER TABLE md_material ADD COLUMN IF NOT EXISTS tracking VARCHAR(16) NOT NULL DEFAULT 'NONE';
COMMENT ON COLUMN md_material.tracking IS 'ERP base_material.tracking 的同步镜像：NONE/LOT/SERIAL';

-- 2) 成品序列号申报留痕
CREATE TABLE IF NOT EXISTS wo_order_serial (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT       NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32),           -- 只为 BaseEntity 映射（AGENTS 坑 15），本表不用
    status         VARCHAR(16),           -- 同上：状态归 ERP，本表不表达任何状态（设计 D1）
    version        INTEGER      DEFAULT 0,
    created_by     BIGINT,
    created_time   TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT,
    updated_time   TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN      DEFAULT FALSE,
    remark         VARCHAR(500),
    work_order_id  BIGINT       NOT NULL,
    work_order_no  VARCHAR(64)  NOT NULL,
    material_id    BIGINT       NOT NULL,
    material_code  VARCHAR(64),
    serial_no      VARCHAR(64)  NOT NULL,
    reported_at    TIMESTAMP    NOT NULL
);

COMMENT ON TABLE wo_order_serial IS '工单完工序列号申报留痕（M66）：ERP 是序列号权威，本表只防重复申报与工单详情展示';
COMMENT ON COLUMN wo_order_serial.material_id IS 'ERP base_material.id（不是 md_material 本地 id）';
COMMENT ON COLUMN wo_order_serial.serial_no IS '序列号，≤64 字符，与 ERP BATCH_MAX_LENGTH 一致';

-- 同物料同号只能申报一次（跨工单也拦）；取消申报走逻辑删除
CREATE UNIQUE INDEX IF NOT EXISTS uk_wo_order_serial ON wo_order_serial (tenant_id, material_id, serial_no)
    WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_wo_order_serial_wo ON wo_order_serial (tenant_id, work_order_id);
