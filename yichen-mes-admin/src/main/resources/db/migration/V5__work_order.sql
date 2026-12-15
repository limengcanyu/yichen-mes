-- V5: 工单执行闭环（工单 / 工序任务 / 报工 / 异常事件 / Outbox）
-- 状态机定义见 docs/state-machine.md；数量字段一律 DECIMAL(18,4)

CREATE TABLE wo_order (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT NOT NULL DEFAULT 0,
    doc_no              VARCHAR(32) UNIQUE,
    version             INT DEFAULT 0,
    source_order_no     VARCHAR(64),
    source_type         VARCHAR(16) DEFAULT 'MANUAL',
    product_material_id BIGINT,
    product_batch_no    VARCHAR(64),
    routing_id          BIGINT NOT NULL,
    plan_qty            DECIMAL(18,4) NOT NULL,
    produced_qty        DECIMAL(18,4) DEFAULT 0,
    scrap_qty           DECIMAL(18,4) DEFAULT 0,
    priority            INT DEFAULT 5,
    plan_start_time     TIMESTAMP,
    plan_end_time       TIMESTAMP,
    actual_start_time   TIMESTAMP,
    actual_end_time     TIMESTAMP,
    created_by          BIGINT,
    created_time        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN DEFAULT FALSE,
    remark              VARCHAR(500),
    status              VARCHAR(16) DEFAULT 'CREATED'
);
CREATE INDEX idx_wo_order_tenant ON wo_order (tenant_id, status);
COMMENT ON TABLE wo_order IS '工单';

CREATE TABLE wo_operation_task (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL DEFAULT 0,
    doc_no        VARCHAR(32),
    version       INT DEFAULT 0,
    work_order_id BIGINT NOT NULL,
    operation_id  BIGINT NOT NULL,
    seq           INT NOT NULL,
    assignee_id   BIGINT,
    station_id    BIGINT,
    equipment_id  BIGINT,
    plan_qty      DECIMAL(18,4) NOT NULL,
    qualified_qty DECIMAL(18,4) DEFAULT 0,
    scrap_qty     DECIMAL(18,4) DEFAULT 0,
    started_at    TIMESTAMP,
    finished_at   TIMESTAMP,
    created_by    BIGINT,
    created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by    BIGINT,
    updated_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted       BOOLEAN DEFAULT FALSE,
    remark        VARCHAR(500),
    status        VARCHAR(16) DEFAULT 'PENDING'
);
CREATE INDEX idx_wo_task_order ON wo_operation_task (work_order_id, seq);
COMMENT ON TABLE wo_operation_task IS '工序任务';

CREATE TABLE wo_work_report (
    id               BIGINT PRIMARY KEY,
    tenant_id        BIGINT NOT NULL DEFAULT 0,
    doc_no           VARCHAR(32) UNIQUE,
    version          INT DEFAULT 0,
    operation_task_id BIGINT NOT NULL,
    qualified_qty    DECIMAL(18,4) NOT NULL,
    scrap_qty        DECIMAL(18,4) DEFAULT 0,
    work_minutes     INT,
    client_ref       VARCHAR(64),
    reported_by      BIGINT,
    reported_at      TIMESTAMP,
    created_by       BIGINT,
    created_time     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by       BIGINT,
    updated_time     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted          BOOLEAN DEFAULT FALSE,
    remark           VARCHAR(500),
    status           VARCHAR(16) DEFAULT 'DRAFT',
    CONSTRAINT uk_work_report_idempotency UNIQUE (operation_task_id, client_ref)
);
CREATE INDEX idx_work_report_task ON wo_work_report (operation_task_id);
COMMENT ON TABLE wo_work_report IS '报工单';

CREATE TABLE wo_exception_event (
    id               BIGINT PRIMARY KEY,
    tenant_id        BIGINT NOT NULL DEFAULT 0,
    doc_no           VARCHAR(32),
    version          INT DEFAULT 0,
    work_order_id    BIGINT NOT NULL,
    operation_task_id BIGINT,
    type             VARCHAR(32) NOT NULL,
    description      VARCHAR(1000),
    resolution       VARCHAR(1000),
    closed_at        TIMESTAMP,
    created_by       BIGINT,
    created_time     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by       BIGINT,
    updated_time     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted          BOOLEAN DEFAULT FALSE,
    remark           VARCHAR(500),
    status           VARCHAR(16) DEFAULT 'OPEN'
);
CREATE INDEX idx_exception_order ON wo_exception_event (work_order_id);
COMMENT ON TABLE wo_exception_event IS '异常事件';

CREATE TABLE sys_outbox (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    topic        VARCHAR(64) NOT NULL,
    payload      TEXT,
    send_status  VARCHAR(16) DEFAULT 'NEW',
    retry_count  INT DEFAULT 0,
    sent_at      TIMESTAMP,
    created_by   BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500),
    status       VARCHAR(16) DEFAULT 'NEW'
);
CREATE INDEX idx_outbox_status ON sys_outbox (send_status);
COMMENT ON TABLE sys_outbox IS 'Outbox 事件（跨系统通知最终一致）';
