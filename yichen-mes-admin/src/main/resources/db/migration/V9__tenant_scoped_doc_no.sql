-- V9: 单号/批次号唯一约束改为租户维度
-- 问题：V5/V6/V8 的 doc_no / batch_no 为全局 UNIQUE，而单号按「租户内」count 递增生成，
--      多租户下不同租户会产生相同单号（如各租户当天首单都是 WO20261206 0001）导致唯一键冲突。
-- 修正：删除全局唯一约束，改为 (tenant_id, doc_no) 部分唯一索引（仅未删除行），与 V3/V4 的租户维度一致。

ALTER TABLE wo_order DROP CONSTRAINT IF EXISTS wo_order_doc_no_key;
CREATE UNIQUE INDEX IF NOT EXISTS uk_wo_order_doc_no ON wo_order (tenant_id, doc_no) WHERE deleted = FALSE;

ALTER TABLE wo_work_report DROP CONSTRAINT IF EXISTS wo_work_report_doc_no_key;
CREATE UNIQUE INDEX IF NOT EXISTS uk_wo_work_report_doc_no ON wo_work_report (tenant_id, doc_no) WHERE deleted = FALSE;

ALTER TABLE tr_batch DROP CONSTRAINT IF EXISTS tr_batch_batch_no_key;
CREATE UNIQUE INDEX IF NOT EXISTS uk_tr_batch_no ON tr_batch (tenant_id, batch_no) WHERE deleted = FALSE;

ALTER TABLE qa_inspection_order DROP CONSTRAINT IF EXISTS qa_inspection_order_doc_no_key;
CREATE UNIQUE INDEX IF NOT EXISTS uk_qa_inspection_order_doc_no ON qa_inspection_order (tenant_id, doc_no) WHERE deleted = FALSE;

ALTER TABLE qa_ncr DROP CONSTRAINT IF EXISTS qa_ncr_doc_no_key;
CREATE UNIQUE INDEX IF NOT EXISTS uk_qa_ncr_doc_no ON qa_ncr (tenant_id, doc_no) WHERE deleted = FALSE;
