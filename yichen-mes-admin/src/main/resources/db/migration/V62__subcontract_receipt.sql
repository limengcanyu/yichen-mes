-- ============================================
-- M120 委外收货台账（V62）
--
-- 一行 = 一次「外协厂送回成品 → ERP 委外收货入库」的动作。
-- 与 M119 的下发台账同样只留痕：入库、凭证（1405/1408/2202）、加工费应付都在 ERP，
-- MES 不重算成本（设计文档 D3），只把 ERP 回执的三个金额落库供页面与完工扣减使用。
--
-- 幂等两层：
--   1) uk_wo_subcontract_receipt_seq (tenant_id, dispatch_id, seq_no)：
--      幂等键 = SUBCON_RCPT:{dispatchId}:{seqNo}，seqNo = 台账已有行数 + 1。
--      并发连点两次算出同一个 seqNo → ERP 幂等回同一张单 → 第二次插入撞这个索引 → 判幂等回既有行。
--      只靠「先查后插」挡不住并发（AGENTS 坑 25 同源）。
--   2) uk_wo_subcontract_receipt_no (tenant_id, erp_receipt_no)：同一张 ERP 收货单只能落一行。
--
-- 不给 wo_subcontract_dispatch 加 received_qty：收货量 = 本表 SUM(quantity)，一处存两处写必然漂。
-- ============================================

CREATE TABLE IF NOT EXISTS wo_subcontract_receipt (
    id                    BIGINT PRIMARY KEY,
    tenant_id             BIGINT        NOT NULL DEFAULT 1,
    version               INTEGER       NOT NULL DEFAULT 0,
    deleted               BOOLEAN       NOT NULL DEFAULT FALSE,
    created_time          TIMESTAMP,
    created_by            BIGINT,
    updated_time          TIMESTAMP,
    updated_by            BIGINT,
    -- BaseEntity 带 doc_no/remark：MyBatis-Plus 默认 SELECT 全部映射列，缺列直接 Unknown column（AGENTS 坑 15）
    doc_no                VARCHAR(64),
    dispatch_id           BIGINT        NOT NULL,
    dispatch_doc_no       VARCHAR(64),
    work_order_id         BIGINT        NOT NULL,
    work_order_doc_no     VARCHAR(64),
    operation_task_id     BIGINT        NOT NULL,
    operation_seq         INTEGER,
    receipt_date          DATE          NOT NULL,
    quantity              DECIMAL(18,4) NOT NULL DEFAULT 0,
    component_cost_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    processing_amount     DECIMAL(18,4) NOT NULL DEFAULT 0,
    total_amount          DECIMAL(18,4) NOT NULL DEFAULT 0,
    erp_receipt_no        VARCHAR(64)   NOT NULL,
    status                VARCHAR(16)   NOT NULL DEFAULT 'POSTED',
    seq_no                INTEGER       NOT NULL DEFAULT 1,
    idempotency_key       VARCHAR(128),
    remark                VARCHAR(500)
);

COMMENT ON TABLE wo_subcontract_receipt IS 'M120 委外收货台账（一行 = 一次委外收货，ERP 是入库与成本的权威）';
COMMENT ON COLUMN wo_subcontract_receipt.dispatch_id IS '委外下发台账 id（wo_subcontract_dispatch.id）';
COMMENT ON COLUMN wo_subcontract_receipt.quantity IS '本次收回成品数量';
COMMENT ON COLUMN wo_subcontract_receipt.component_cost_amount IS 'ERP 回执：本次收走的我方供料成本（按已发料金额比例摊、末次吸尾差）';
COMMENT ON COLUMN wo_subcontract_receipt.processing_amount IS 'ERP 回执：本次加工费 = 数量 × 加工费单价';
COMMENT ON COLUMN wo_subcontract_receipt.total_amount IS 'ERP 回执：成品入库成本合计 = 料钱 + 加工费';
COMMENT ON COLUMN wo_subcontract_receipt.erp_receipt_no IS 'ERP 收货单号（SCR...）';
COMMENT ON COLUMN wo_subcontract_receipt.seq_no IS '本委外单的第几次收货；幂等键 SUBCON_RCPT:{dispatchId}:{seqNo} 的一部分';
COMMENT ON COLUMN wo_subcontract_receipt.status IS 'POSTED 已过账（同步调用，没有中间态）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_wo_subcontract_receipt_seq
    ON wo_subcontract_receipt (tenant_id, dispatch_id, seq_no)
    WHERE deleted = FALSE;

CREATE UNIQUE INDEX IF NOT EXISTS uk_wo_subcontract_receipt_no
    ON wo_subcontract_receipt (tenant_id, erp_receipt_no)
    WHERE deleted = FALSE;

CREATE INDEX IF NOT EXISTS idx_wo_subcontract_receipt_order
    ON wo_subcontract_receipt (tenant_id, work_order_id)
    WHERE deleted = FALSE;
