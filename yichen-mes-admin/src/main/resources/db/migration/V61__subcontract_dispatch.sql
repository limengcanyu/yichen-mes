-- ============================================
-- M119 委外下发与发料：下发台账表 + 领料单委外场景两列（V61）
--
-- 下发台账（wo_subcontract_dispatch）：一行 = 一次「把工单某道委外工序变成 ERP 委外单」的动作。
--   ERP 是委外单的权威，MES 只留痕：ERP 单号 + 本页幂等键，失败原因也落库（页面可重试）。
--   (tenant_id, operation_task_id) 部分唯一：同一道工序任务只允许一条在途台账，
--   并发点两次按钮由数据库兜底（不能靠「先查后插」，见 AGENTS 坑 25 同源）。
--
-- wo_material_issue 两列：领料单要能表达「这张单是委外发料」，并挂到 ERP 委外单号上。
--   issue_scene = NORMAL 普通领料（走 /inventory/outbound，MES_OUT）
--               = SUBCONTRACT 委外发料（走 /purchase/subcontracts/{bizNo}/issues，SUBCON_OUT）
--   两条路都会写流水与记账，混用会双扣库存双记 1405（设计文档 D4）。
-- ============================================

CREATE TABLE IF NOT EXISTS wo_subcontract_dispatch (
    id                 BIGINT PRIMARY KEY,
    tenant_id          BIGINT       NOT NULL DEFAULT 1,
    version            INTEGER      NOT NULL DEFAULT 0,
    deleted            BOOLEAN      NOT NULL DEFAULT FALSE,
    created_time       TIMESTAMP,
    created_by         BIGINT,
    updated_time       TIMESTAMP,
    updated_by         BIGINT,
    doc_no             VARCHAR(64),
    work_order_id      BIGINT       NOT NULL,
    work_order_doc_no  VARCHAR(64),
    operation_task_id  BIGINT       NOT NULL,
    operation_seq      INTEGER,
    operation_code     VARCHAR(64),
    operation_name     VARCHAR(128),
    supplier_id        BIGINT,
    supplier_name      VARCHAR(128),
    qty                BIGINT       NOT NULL DEFAULT 0,
    unit_price         DECIMAL(18,4) NOT NULL DEFAULT 0,
    processing_amount  DECIMAL(18,4) NOT NULL DEFAULT 0,
    erp_biz_no         VARCHAR(64),
    external_no        VARCHAR(64),
    status             VARCHAR(32)  NOT NULL DEFAULT 'NEW',
    error_msg          VARCHAR(500),
    idempotency_key    VARCHAR(128),
    -- BaseEntity 带 remark：MyBatis-Plus 默认 SELECT 全部映射列，缺列直接 Unknown column（AGENTS 坑 15）
    remark             VARCHAR(500)
);

COMMENT ON TABLE wo_subcontract_dispatch IS 'M119 委外工序下发台账（一行 = 一道委外工序下发成一张 ERP 委外单）';
COMMENT ON COLUMN wo_subcontract_dispatch.operation_task_id IS '工单工序任务 id（wo_operation_task.id）';
COMMENT ON COLUMN wo_subcontract_dispatch.qty IS '委外数量 = 工序任务计划量';
COMMENT ON COLUMN wo_subcontract_dispatch.processing_amount IS '加工费金额 = 数量 × 加工费单价';
COMMENT ON COLUMN wo_subcontract_dispatch.erp_biz_no IS 'ERP 委外单号（SC...），ERP 是委外单权威';
COMMENT ON COLUMN wo_subcontract_dispatch.external_no IS '传给 ERP 的 externalNo，ERP 按 (external_no, source_ref) 去重';
COMMENT ON COLUMN wo_subcontract_dispatch.status IS 'NEW 待下发 / SENT 已下发 / FAILED 下发失败（可重试）';

CREATE INDEX IF NOT EXISTS idx_wo_subcontract_dispatch_order
    ON wo_subcontract_dispatch (tenant_id, work_order_id);

CREATE UNIQUE INDEX IF NOT EXISTS uk_wo_subcontract_dispatch_task
    ON wo_subcontract_dispatch (tenant_id, operation_task_id)
    WHERE deleted = FALSE;

ALTER TABLE wo_material_issue ADD COLUMN issue_scene    VARCHAR(32) NOT NULL DEFAULT 'NORMAL';
ALTER TABLE wo_material_issue ADD COLUMN subcontract_no VARCHAR(64);

COMMENT ON COLUMN wo_material_issue.issue_scene IS 'M119 发料场景：NORMAL 普通领料 / SUBCONTRACT 委外发料';
COMMENT ON COLUMN wo_material_issue.subcontract_no IS 'M119 委外发料对应的 ERP 委外单号（SC...），普通领料为空';
