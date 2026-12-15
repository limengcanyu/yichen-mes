-- V8: 质量检验闭环（检验计划 / 检验单 / 检验项 / NCR）

CREATE TABLE qa_inspection_plan (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT NOT NULL DEFAULT 0,
    doc_no          VARCHAR(32),
    version         INT DEFAULT 0,
    code            VARCHAR(64) NOT NULL,
    name            VARCHAR(128) NOT NULL,
    inspection_type VARCHAR(16) NOT NULL,
    material_id     BIGINT,
    operation_id    BIGINT,
    sample_rule     VARCHAR(1000),
    created_by      BIGINT,
    created_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN DEFAULT FALSE,
    remark          VARCHAR(500),
    status          VARCHAR(16) DEFAULT 'ENABLED'
);
COMMENT ON TABLE qa_inspection_plan IS '检验计划';

CREATE TABLE qa_inspection_order (
    id                     BIGINT PRIMARY KEY,
    tenant_id              BIGINT NOT NULL DEFAULT 0,
    doc_no                 VARCHAR(32) UNIQUE,
    version                INT DEFAULT 0,
    plan_id                BIGINT,
    operation_task_id      BIGINT,
    work_order_id          BIGINT,
    batch_no               VARCHAR(64),
    inspection_type        VARCHAR(16),
    sample_qty             DECIMAL(18,4),
    result                 VARCHAR(16),
    inspector_id           BIGINT,
    inspected_at           TIMESTAMP,
    reviewer_id            BIGINT,
    concession_approver_id BIGINT,
    concession_reason      VARCHAR(500),
    reinspect_of           BIGINT,
    created_by             BIGINT,
    created_time           TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by             BIGINT,
    updated_time           TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted                BOOLEAN DEFAULT FALSE,
    remark                 VARCHAR(500),
    status                 VARCHAR(16) DEFAULT 'CREATED'
);
CREATE INDEX idx_insp_order_task ON qa_inspection_order (operation_task_id);
CREATE INDEX idx_insp_order_order ON qa_inspection_order (work_order_id);
COMMENT ON TABLE qa_inspection_order IS '检验单';

CREATE TABLE qa_inspection_item (
    id                 BIGINT PRIMARY KEY,
    tenant_id          BIGINT NOT NULL DEFAULT 0,
    doc_no             VARCHAR(32),
    version            INT DEFAULT 0,
    inspection_order_id BIGINT NOT NULL,
    item_name          VARCHAR(128) NOT NULL,
    spec               VARCHAR(256),
    measured_value     VARCHAR(128),
    upper_value        DECIMAL(18,4),
    lower_value        DECIMAL(18,4),
    unit               VARCHAR(32),
    method             VARCHAR(128),
    judgement          VARCHAR(8),
    created_by         BIGINT,
    created_time       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by         BIGINT,
    updated_time       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted            BOOLEAN DEFAULT FALSE,
    remark             VARCHAR(500),
    status             VARCHAR(16) DEFAULT 'ACTIVE'
);
CREATE INDEX idx_insp_item_order ON qa_inspection_item (inspection_order_id);
COMMENT ON TABLE qa_inspection_item IS '检验项记录';

CREATE TABLE qa_ncr (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT NOT NULL DEFAULT 0,
    doc_no              VARCHAR(32) UNIQUE,
    version             INT DEFAULT 0,
    inspection_order_id BIGINT,
    source_type         VARCHAR(16),
    defect_code         VARCHAR(64) NOT NULL,
    description         VARCHAR(1000),
    qty                 DECIMAL(18,4),
    disposition         VARCHAR(16),
    reviewer_id         BIGINT,
    reviewed_at         TIMESTAMP,
    reinspection_order_id BIGINT,
    rework_task_id      BIGINT,
    created_by          BIGINT,
    created_time        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN DEFAULT FALSE,
    remark              VARCHAR(500),
    status              VARCHAR(16) DEFAULT 'OPEN'
);
CREATE INDEX idx_ncr_inspection ON qa_ncr (inspection_order_id);
COMMENT ON TABLE qa_ncr IS 'NCR 不合格品';
