-- ============================================
-- V25: 净需求推送采购申请的批次记录
-- 一次「生成请购单」= 一条批次记录；doc_no 同时作为 ERP 幂等键
-- ============================================

CREATE TABLE req_purchase_push (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'PENDING',   -- PENDING / SUCCESS / FAILED
    external_no  VARCHAR(64),
    erp_biz_no   VARCHAR(32),
    erp_status   VARCHAR(16),
    line_count   INT DEFAULT 0,
    total_amount DECIMAL(18,4) DEFAULT 0,
    error_msg    VARCHAR(500),
    payload_json TEXT,
    requested_by BIGINT,
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_req_purchase_push_doc_no ON req_purchase_push (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_req_purchase_push_created ON req_purchase_push (tenant_id, created_time);
COMMENT ON TABLE req_purchase_push IS '净需求推送 ERP 采购申请的批次记录';
COMMENT ON COLUMN req_purchase_push.doc_no IS 'MES 批次号 RP<yyyyMMdd>-<3位>，同时是 ERP 幂等键';
COMMENT ON COLUMN req_purchase_push.erp_biz_no IS 'ERP 请购单号 PR...';

-- 按钮权限：生成请购单（挂在工作台工单菜单下，不影响既有菜单权限）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 65, 31, '生成请购单', 'exe:requirement:push', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 65 OR code = 'exe:requirement:push');

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id, CURRENT_TIMESTAMP
FROM sys_permission p
WHERE p.code = 'exe:requirement:push'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
