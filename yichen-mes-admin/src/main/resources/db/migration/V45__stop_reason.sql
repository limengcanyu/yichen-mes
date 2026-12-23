-- M35 停机原因与损失分析：停机原因主数据 + 状态区间原因列（ISO 22400 六大损失 / TEEP 口径）
-- 设计见 docs/stop-reason-loss-design.md

CREATE TABLE IF NOT EXISTS dev_stop_reason (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32),
    status VARCHAR(16) DEFAULT 'ENABLED',
    version INT DEFAULT 0,
    code VARCHAR(32) NOT NULL,
    name VARCHAR(64) NOT NULL,
    loss_category VARCHAR(24) NOT NULL,
    planned BOOLEAN DEFAULT FALSE,
    enabled BOOLEAN DEFAULT TRUE,
    sort_no INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_dev_stop_reason_code
    ON dev_stop_reason (tenant_id, code) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_dev_stop_reason_sort ON dev_stop_reason (tenant_id, sort_no);

COMMENT ON TABLE dev_stop_reason IS '停机原因主数据：帕累托与损失瀑布的分类依据';
COMMENT ON COLUMN dev_stop_reason.code IS '稳定编码，区间只存它；建后不允许修改';
COMMENT ON COLUMN dev_stop_reason.loss_category IS
    'EQUIP_FAILURE 设备故障 / SETUP_ADJUST 换型调整 / IDLE_MINOR 小停 / SPEED_LOSS 降速 / QUALITY_LOSS 质量缺陷 / STARTUP_LOSS 试车 / EXTERNAL 外部因素';
COMMENT ON COLUMN dev_stop_reason.planned IS 'TRUE=计划停机（保养/无订单/休息），从 OEE 可用时间里扣除';

-- 区间加原因：只存 code，不冗余名称（改主数据名称后报表立刻跟着变）
ALTER TABLE dev_state_span ADD COLUMN IF NOT EXISTS reason_code VARCHAR(32);
ALTER TABLE dev_state_span ADD COLUMN IF NOT EXISTS reason_updated_by BIGINT;
ALTER TABLE dev_state_span ADD COLUMN IF NOT EXISTS reason_updated_time TIMESTAMP;

CREATE INDEX IF NOT EXISTS idx_dev_state_span_reason
    ON dev_state_span (tenant_id, reason_code);

COMMENT ON COLUMN dev_state_span.reason_code IS '停机原因编码，空=未分类；只有 DOWN 区间允许补';
COMMENT ON COLUMN dev_state_span.reason_updated_by IS '补录人；采集写入时为空';
COMMENT ON COLUMN dev_state_span.reason_updated_time IS '补录时间；同一原因重复补录不刷新';

-- 权限：设备接入 → 停机原因（动态取号，禁止写死 id；见 AGENTS 坑 48/56）
INSERT INTO sys_permission (id, name, code, type, parent_id, path, sort_no, status)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       '停机原因', 'collector:stop-reason', 'MENU', 15, '/collector/stop-reasons', 6, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'collector:stop-reason');

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id, CURRENT_TIMESTAMP
FROM sys_permission p
WHERE p.code = 'collector:stop-reason'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);

-- 原因种子（演示租户 1，幂等）：六大损失 + 外部因素；IDLE_MINOR 不给种子（由「微停」行覆盖），
-- SPEED_LOSS 不给种子（降速不是停机，不该落区间）
INSERT INTO dev_stop_reason (id, tenant_id, status, code, name, loss_category, planned, enabled, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM dev_stop_reason) + s.ord,
       1, 'ENABLED', s.code, s.name, s.category, s.planned, TRUE, s.sort_no
FROM (VALUES
    (1, 'PM',            '计划保养',   'EXTERNAL',      TRUE,  10),
    (2, 'NO_ORDER',      '无订单',     'EXTERNAL',      TRUE,  20),
    (3, 'BREAK',         '休息交接班', 'EXTERNAL',      TRUE,  30),
    (4, 'EQUIP_FAULT',   '设备故障',   'EQUIP_FAILURE', FALSE, 40),
    (5, 'SETUP',         '换型调整',   'SETUP_ADJUST',  FALSE, 50),
    (6, 'MATERIAL_WAIT', '缺料等待',   'EXTERNAL',      FALSE, 60),
    (7, 'QUALITY_HOLD',  '质量待判',   'QUALITY_LOSS',  FALSE, 70),
    (8, 'TRIAL',         '试车首件',   'STARTUP_LOSS',  FALSE, 80)
) AS s(ord, code, name, category, planned, sort_no)
WHERE NOT EXISTS (SELECT 1 FROM dev_stop_reason r WHERE r.tenant_id = 1 AND r.code = s.code);
