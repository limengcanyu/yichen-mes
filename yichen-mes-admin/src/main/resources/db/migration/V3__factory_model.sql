-- ============================================
-- V3: 工厂建模（厂区 / 车间 / 产线 / 工位 / 设备）
-- 通用字段：id / tenant_id / version / 审计字段 / deleted
-- ============================================

-- 厂区
CREATE TABLE base_factory (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    code         VARCHAR(64) NOT NULL,
    name         VARCHAR(128) NOT NULL,
    address      VARCHAR(256),
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_factory_code ON base_factory (tenant_id, code) WHERE deleted = FALSE;
COMMENT ON TABLE base_factory IS '厂区';

-- 车间
CREATE TABLE base_workshop (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    factory_id   BIGINT NOT NULL,
    code         VARCHAR(64) NOT NULL,
    name         VARCHAR(128) NOT NULL,
    parent_id    BIGINT,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_workshop_code ON base_workshop (tenant_id, code) WHERE deleted = FALSE;
CREATE INDEX idx_workshop_factory ON base_workshop (factory_id);
COMMENT ON TABLE base_workshop IS '车间';

-- 产线
CREATE TABLE base_production_line (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT NOT NULL DEFAULT 0,
    doc_no            VARCHAR(32),
    version           INT DEFAULT 0,
    workshop_id       BIGINT NOT NULL,
    code              VARCHAR(64) NOT NULL,
    name              VARCHAR(128) NOT NULL,
    capacity_per_hour DECIMAL(18,4),
    status            VARCHAR(16) DEFAULT 'ENABLED',
    created_by        BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN DEFAULT FALSE,
    remark            VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_line_code ON base_production_line (tenant_id, code) WHERE deleted = FALSE;
CREATE INDEX idx_line_workshop ON base_production_line (workshop_id);
COMMENT ON TABLE base_production_line IS '产线';

-- 工位
CREATE TABLE base_station (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32),
    version        INT DEFAULT 0,
    line_id        BIGINT NOT NULL,
    code           VARCHAR(64) NOT NULL,
    name           VARCHAR(128) NOT NULL,
    station_type   VARCHAR(32),
    is_key_station BOOLEAN DEFAULT FALSE,
    status         VARCHAR(16) DEFAULT 'IDLE',
    created_by     BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN DEFAULT FALSE,
    remark         VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_station_code ON base_station (tenant_id, code) WHERE deleted = FALSE;
CREATE INDEX idx_station_line ON base_station (line_id);
COMMENT ON TABLE base_station IS '工位';

-- 设备台账
CREATE TABLE base_equipment (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    code         VARCHAR(64) NOT NULL,
    name         VARCHAR(128) NOT NULL,
    station_id   BIGINT,
    model        VARCHAR(128),
    vendor       VARCHAR(128),
    status       VARCHAR(16) DEFAULT 'IDLE',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_equipment_code ON base_equipment (tenant_id, code) WHERE deleted = FALSE;
CREATE INDEX idx_equipment_station ON base_equipment (station_id);
COMMENT ON TABLE base_equipment IS '设备台账';
