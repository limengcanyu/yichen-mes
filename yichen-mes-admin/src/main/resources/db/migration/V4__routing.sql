-- ============================================
-- V4: 工艺路线（路线头 / 工序 / 作业步骤）
-- ============================================

-- 工艺路线头
CREATE TABLE base_routing (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT NOT NULL DEFAULT 0,
    doc_no            VARCHAR(32),
    version           INT DEFAULT 0,
    code              VARCHAR(64) NOT NULL,
    name              VARCHAR(128) NOT NULL,
    route_version     VARCHAR(32),
    product_material_id BIGINT,
    status            VARCHAR(16) DEFAULT 'DRAFT',
    created_by        BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN DEFAULT FALSE,
    remark            VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_routing_code ON base_routing (tenant_id, code, route_version) WHERE deleted = FALSE;
COMMENT ON TABLE base_routing IS '工艺路线头';

-- 工序
CREATE TABLE base_operation (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT NOT NULL DEFAULT 0,
    doc_no              VARCHAR(32),
    version             INT DEFAULT 0,
    routing_id          BIGINT NOT NULL,
    seq                 INT NOT NULL,
    code                VARCHAR(64) NOT NULL,
    name                VARCHAR(128) NOT NULL,
    station_type        VARCHAR(32),
    std_minutes         DECIMAL(18,4),
    is_key_operation    BOOLEAN DEFAULT FALSE,
    inspection_required BOOLEAN DEFAULT FALSE,
    inspection_plan_id  BIGINT,
    work_instruction    VARCHAR(1000),
    status              VARCHAR(16) DEFAULT 'ENABLED',
    created_by          BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN DEFAULT FALSE,
    remark              VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_operation_seq ON base_operation (routing_id, seq) WHERE deleted = FALSE;
CREATE INDEX idx_operation_routing ON base_operation (routing_id);
COMMENT ON TABLE base_operation IS '工序';

-- 作业步骤
CREATE TABLE base_operation_step (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT NOT NULL DEFAULT 0,
    doc_no          VARCHAR(32),
    version         INT DEFAULT 0,
    operation_id    BIGINT NOT NULL,
    seq             INT NOT NULL,
    instruction     VARCHAR(1000),
    is_scan_required BOOLEAN DEFAULT FALSE,
    param_spec      TEXT,
    status          VARCHAR(16) DEFAULT 'ENABLED',
    created_by      BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN DEFAULT FALSE,
    remark          VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_step_seq ON base_operation_step (operation_id, seq) WHERE deleted = FALSE;
CREATE INDEX idx_step_operation ON base_operation_step (operation_id);
COMMENT ON TABLE base_operation_step IS '作业步骤';
