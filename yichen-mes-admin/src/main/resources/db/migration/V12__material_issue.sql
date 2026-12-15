-- V12: 领料发料单（M7-B 物料消耗 → ERP 出库回写）
-- 头行结构；发料确认时扣批次、写谱系边并写 Outbox(MATERIAL_ISSUED)

CREATE TABLE wo_material_issue (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    work_order_id BIGINT NOT NULL,
    work_order_doc_no VARCHAR(32),
    issue_time TIMESTAMP,
    issued_by BIGINT,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'DRAFT'
);

CREATE UNIQUE INDEX uk_wo_material_issue_doc_no
    ON wo_material_issue (tenant_id, doc_no) WHERE deleted = FALSE;

CREATE TABLE wo_material_issue_line (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    issue_id BIGINT NOT NULL,
    line_no INT NOT NULL,
    material_id BIGINT NOT NULL,
    material_code VARCHAR(64),
    required_qty DECIMAL(18,4),
    issue_qty DECIMAL(18,4) NOT NULL,
    batch_id BIGINT,
    batch_no VARCHAR(64),
    operation_task_id BIGINT,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'DRAFT'
);

CREATE INDEX idx_issue_line_header ON wo_material_issue_line (issue_id);

COMMENT ON TABLE wo_material_issue IS '领料发料单头：工单领料，ISSUED 时扣批次并推送 ERP 出库';
COMMENT ON TABLE wo_material_issue_line IS '领料发料单行：batch_id 为空表示该物料不做批次管理';

-- 生产执行菜单下的「领料发料」页面权限（V2 中 30 = 生产执行，31 = 工单管理）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
VALUES (32, 30, '领料发料', 'exe:material:issue', 'MENU', '/execution/issues', 2);

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
VALUES (70032, 1, 32, CURRENT_TIMESTAMP);
