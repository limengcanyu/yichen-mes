-- V42: 采集通道（PLC 直采）与点位
-- 设计见 docs/collector-adapter-design.md
-- 一条通道 = 一个物理从站（host + port + unit_id）；点位挂采集设备，语义仍是 COUNT/SCRAP/STATE

CREATE TABLE dev_channel (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ACTIVE',
    name VARCHAR(64) NOT NULL,
    protocol VARCHAR(16) NOT NULL,
    host VARCHAR(128),
    port INT,
    unit_id INT DEFAULT 1,
    timeout_ms INT DEFAULT 2000,
    poll_interval_ms INT DEFAULT 5000,
    max_fail INT DEFAULT 3,
    fail_count INT DEFAULT 0,
    last_error VARCHAR(500),
    last_error_at TIMESTAMP,
    last_poll_at TIMESTAMP,
    last_ok_at TIMESTAMP,
    config_enc VARCHAR(2048),
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_dev_channel_name ON dev_channel (tenant_id, name) WHERE deleted = FALSE;
CREATE INDEX idx_dev_channel_tenant ON dev_channel (tenant_id, status);
COMMENT ON TABLE dev_channel IS '采集通道：MES 主动读取的物理连接（协议 + 地址 + 轮询节奏 + 健康度）';
COMMENT ON COLUMN dev_channel.status IS 'ACTIVE 正常 / PAUSED 人工停用 / FAULT 连续失败';
COMMENT ON COLUMN dev_channel.protocol IS 'MODBUS_TCP / SIM（OPC_UA 预留）';
COMMENT ON COLUMN dev_channel.poll_interval_ms IS '期望轮询间隔；实际不短于 yichen.mes.collector.poll-scan-ms';

CREATE TABLE dev_point (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    channel_id BIGINT NOT NULL,
    collector_device_id BIGINT NOT NULL,
    name VARCHAR(64),
    semantic VARCHAR(16) NOT NULL,
    address VARCHAR(64) NOT NULL,
    data_type VARCHAR(16) DEFAULT 'UINT16',
    little_word BOOLEAN DEFAULT FALSE,
    counter_mode VARCHAR(8) DEFAULT 'DELTA',
    scale_factor DECIMAL(18,6) DEFAULT 1,
    value_offset DECIMAL(18,6) DEFAULT 0,
    pulse_qty DECIMAL(18,4) DEFAULT 1,
    state_map VARCHAR(255),
    last_value DECIMAL(18,6),
    last_stable_state VARCHAR(16),
    sim_mode VARCHAR(16),
    sim_value DECIMAL(18,6),
    last_error VARCHAR(500),
    last_error_at TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_dev_point_addr ON dev_point (tenant_id, channel_id, address, semantic) WHERE deleted = FALSE;
CREATE INDEX idx_dev_point_device ON dev_point (collector_device_id);
CREATE INDEX idx_dev_point_channel ON dev_point (channel_id);
COMMENT ON TABLE dev_point IS '采集点位：一条通道上的一个寄存器/线圈，转成 COUNT/SCRAP/STATE 三种信号之一';
COMMENT ON COLUMN dev_point.semantic IS 'COUNT 计数 / SCRAP 报废 / STATE 设备状态';
COMMENT ON COLUMN dev_point.address IS 'COIL:5 / DISCRETE:2 / HOLDING:100 / INPUT:0（协议原始 0 基址）';
COMMENT ON COLUMN dev_point.data_type IS 'BOOL / INT16 / UINT16 / INT32 / UINT32 / FLOAT32';
COMMENT ON COLUMN dev_point.counter_mode IS 'DELTA 读累计值算增量 / LEVEL 读脉冲边沿';
COMMENT ON COLUMN dev_point.state_map IS '状态映射，如 0=RUNNING,1=DOWN,2=IDLE';
COMMENT ON COLUMN dev_point.last_value IS '上次读到的原始值（DELTA 增量与 LEVEL 边沿判断都用它）';
