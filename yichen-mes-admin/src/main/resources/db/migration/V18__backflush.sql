-- M8-C BOM 倒冲领料（Backflush）：BOM 行开关 + 领料单来源 + 倒冲流水
-- 对标 SAP 261 倒冲 / Oracle Backflush / 用友倒冲领料：完工按产出后扣料，扣减复用领料单链路。

-- 1) BOM 行：是否倒冲（默认关，显式开启才动库存）
ALTER TABLE base_bom_line ADD COLUMN IF NOT EXISTS backflush BOOLEAN DEFAULT FALSE;

-- 2) 领料单区分来源：MANUAL 手工 / BACKFLUSH 倒冲自动生成
ALTER TABLE wo_material_issue ADD COLUMN IF NOT EXISTS issue_type VARCHAR(16) DEFAULT 'MANUAL';
ALTER TABLE wo_material_issue ADD COLUMN IF NOT EXISTS source_task_id BIGINT;

-- 3) 倒冲流水：一条报工只能倒冲一次（report_id 唯一），累计口径的事实来源
CREATE TABLE IF NOT EXISTS wo_backflush (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    work_order_id BIGINT NOT NULL,
    work_order_doc_no VARCHAR(32),
    task_id BIGINT NOT NULL,
    report_id BIGINT NOT NULL,
    issue_id BIGINT,
    status VARCHAR(16) NOT NULL,
    message VARCHAR(500),
    version INT DEFAULT 0,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wo_backflush_report ON wo_backflush(report_id) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_wo_backflush_order ON wo_backflush(work_order_id) WHERE deleted = FALSE;
