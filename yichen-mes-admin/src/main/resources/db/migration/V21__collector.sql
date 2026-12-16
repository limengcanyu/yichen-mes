-- V21: 工位数据采集网关（设备凭据 / 原始信号 / 待报工聚合桶）+ 设备接入页菜单权限

CREATE TABLE md_collector_device (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    app_key VARCHAR(64) NOT NULL,
    secret_enc VARCHAR(512) NOT NULL,
    equipment_id BIGINT NOT NULL,
    station_id BIGINT,
    batch_size INT DEFAULT 10,
    flush_seconds INT DEFAULT 60,
    last_signal_time TIMESTAMP,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);
-- app_key 全局唯一：认证发生在拿到租户之前
CREATE UNIQUE INDEX uk_md_collector_device_app_key ON md_collector_device (app_key) WHERE deleted = FALSE;
COMMENT ON TABLE md_collector_device IS '设备采集接入凭据（全局表，需加入租户忽略清单）';

CREATE TABLE dev_signal (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    status VARCHAR(16),
    device_id BIGINT NOT NULL,
    app_key VARCHAR(64),
    signal_id VARCHAR(64) NOT NULL,
    signal_type VARCHAR(16) NOT NULL,
    qty DECIMAL(18,4),
    state VARCHAR(16),
    occurred_at TIMESTAMP,
    task_id BIGINT,
    process_status VARCHAR(16) DEFAULT 'QUEUED',
    process_msg VARCHAR(500),
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_dev_signal ON dev_signal (tenant_id, device_id, signal_id) WHERE deleted = FALSE;
CREATE INDEX idx_dev_signal_device ON dev_signal (device_id, created_time DESC);
COMMENT ON TABLE dev_signal IS '设备原始信号流水（幂等：device_id + signal_id）';

CREATE TABLE dev_counter (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    status VARCHAR(16),
    task_id BIGINT NOT NULL,
    device_id BIGINT,
    pending_qualified DECIMAL(18,4) DEFAULT 0,
    pending_scrap DECIMAL(18,4) DEFAULT 0,
    first_signal_time TIMESTAMP,
    last_flush_time TIMESTAMP,
    fail_count INT DEFAULT 0,
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_dev_counter_task ON dev_counter (tenant_id, task_id) WHERE deleted = FALSE;
COMMENT ON TABLE dev_counter IS '采集信号待报工聚合桶（按工序任务一行）';

-- 停机事件要能按设备反查与关闭（采集 STATE=DOWN 自动开、RUNNING 自动关）
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS equipment_id BIGINT;
CREATE INDEX IF NOT EXISTS idx_wo_exception_equipment ON wo_exception_event (equipment_id);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 15, 10, '设备接入', 'collector:device', 'MENU', '/collector/devices', 5
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 15);

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
SELECT 70066, 1, 15, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_role_permission WHERE id = 70066);
