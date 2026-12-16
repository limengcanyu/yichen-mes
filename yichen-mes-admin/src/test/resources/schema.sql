-- H2 测试表结构（PostgreSQL 兼容模式），新增表后需同步更新此文件
CREATE TABLE IF NOT EXISTS sys_tenant (
    id BIGINT PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS sys_user (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    org_id BIGINT,
    username VARCHAR(64) NOT NULL,
    password VARCHAR(128) NOT NULL,
    real_name VARCHAR(64),
    mobile VARCHAR(20),
    email VARCHAR(128),
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS sys_org (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    version INT DEFAULT 0,
    parent_id BIGINT,
    name VARCHAR(128) NOT NULL,
    code VARCHAR(64),
    sort_no INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS sys_role (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    name VARCHAR(64) NOT NULL,
    code VARCHAR(64) NOT NULL,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS sys_permission (
    id BIGINT PRIMARY KEY,
    version INT DEFAULT 0,
    name VARCHAR(64) NOT NULL,
    code VARCHAR(128) NOT NULL,
    type VARCHAR(16) DEFAULT 'MENU',
    parent_id BIGINT DEFAULT 0,
    path VARCHAR(128),
    sort_no INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS sys_user_role (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS sys_role_permission (
    id BIGINT PRIMARY KEY,
    role_id BIGINT NOT NULL,
    permission_id BIGINT NOT NULL,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- V3 工厂建模
CREATE TABLE IF NOT EXISTS base_factory (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, address VARCHAR(256), status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS base_workshop (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    factory_id BIGINT NOT NULL, code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, parent_id BIGINT, status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS base_production_line (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    workshop_id BIGINT NOT NULL, code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, capacity_per_hour DECIMAL(18,4), status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS base_station (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    line_id BIGINT NOT NULL, code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, station_type VARCHAR(32), is_key_station BOOLEAN DEFAULT FALSE, status VARCHAR(16) DEFAULT 'IDLE',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS base_equipment (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, station_id BIGINT, model VARCHAR(128), vendor VARCHAR(128), status VARCHAR(16) DEFAULT 'IDLE',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

-- V4 工艺路线
CREATE TABLE IF NOT EXISTS base_routing (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, route_version VARCHAR(32), product_material_id BIGINT, status VARCHAR(16) DEFAULT 'DRAFT',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS base_operation (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    routing_id BIGINT NOT NULL, seq INT NOT NULL, code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, station_type VARCHAR(32), std_minutes DECIMAL(18,4),
    is_key_operation BOOLEAN DEFAULT FALSE, inspection_required BOOLEAN DEFAULT FALSE, inspection_plan_id BIGINT, work_instruction VARCHAR(1000), status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS base_operation_step (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    operation_id BIGINT NOT NULL, seq INT NOT NULL, instruction VARCHAR(1000), is_scan_required BOOLEAN DEFAULT FALSE, param_spec TEXT, status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

-- V5 工单执行闭环
CREATE TABLE IF NOT EXISTS wo_order (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    source_order_no VARCHAR(64), source_type VARCHAR(16) DEFAULT 'MANUAL', product_material_id BIGINT, product_batch_no VARCHAR(64),
    routing_id BIGINT NOT NULL, plan_qty DECIMAL(18,4) NOT NULL, produced_qty DECIMAL(18,4) DEFAULT 0, scrap_qty DECIMAL(18,4) DEFAULT 0,
    priority INT DEFAULT 5, plan_start_time TIMESTAMP, plan_end_time TIMESTAMP, actual_start_time TIMESTAMP, actual_end_time TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'CREATED',
    CONSTRAINT uk_wo_order_doc_no UNIQUE (tenant_id, doc_no)
);
CREATE TABLE IF NOT EXISTS wo_operation_task (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    work_order_id BIGINT NOT NULL, operation_id BIGINT NOT NULL, seq INT NOT NULL,
    assignee_id BIGINT, station_id BIGINT, equipment_id BIGINT,
    plan_qty DECIMAL(18,4) NOT NULL, qualified_qty DECIMAL(18,4) DEFAULT 0, scrap_qty DECIMAL(18,4) DEFAULT 0,
    started_at TIMESTAMP, finished_at TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'PENDING'
);
CREATE TABLE IF NOT EXISTS wo_work_report (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    operation_task_id BIGINT NOT NULL, qualified_qty DECIMAL(18,4) NOT NULL, scrap_qty DECIMAL(18,4) DEFAULT 0,
    work_minutes INT, client_ref VARCHAR(64), reported_by BIGINT, reported_at TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'DRAFT',
    CONSTRAINT uk_wo_work_report_doc_no UNIQUE (tenant_id, doc_no)
);
CREATE TABLE IF NOT EXISTS wo_exception_event (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    work_order_id BIGINT NOT NULL, operation_task_id BIGINT, equipment_id BIGINT, type VARCHAR(32) NOT NULL,
    description VARCHAR(1000), resolution VARCHAR(1000), closed_at TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'OPEN'
);
CREATE TABLE IF NOT EXISTS sys_outbox (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    topic VARCHAR(64) NOT NULL, payload TEXT, send_status VARCHAR(16) DEFAULT 'NEW', retry_count INT DEFAULT 0, sent_at TIMESTAMP,
    last_error VARCHAR(500), next_retry_at TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'NEW'
);

-- V6 批次追溯
CREATE TABLE IF NOT EXISTS tr_batch (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    batch_no VARCHAR(64), material_id BIGINT, material_code VARCHAR(64), batch_type VARCHAR(16) NOT NULL,
    qty DECIMAL(18,4) NOT NULL, remaining_qty DECIMAL(18,4) NOT NULL, supplier_id BIGINT, source_order_no VARCHAR(64),
    work_order_id BIGINT, expire_date DATE,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'AVAILABLE',
    CONSTRAINT uk_tr_batch_no UNIQUE (tenant_id, batch_no)
);
CREATE TABLE IF NOT EXISTS tr_genealogy_edge (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    input_batch_id BIGINT, output_batch_id BIGINT, work_order_id BIGINT, operation_task_id BIGINT,
    qty DECIMAL(18,4), edge_type VARCHAR(16), occurred_at TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'ACTIVE'
);

-- V8 质量检验
CREATE TABLE IF NOT EXISTS qa_inspection_plan (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, inspection_type VARCHAR(16) NOT NULL,
    material_id BIGINT, operation_id BIGINT, sample_rule VARCHAR(1000),
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'ENABLED'
);
CREATE TABLE IF NOT EXISTS qa_inspection_order (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    plan_id BIGINT, operation_task_id BIGINT, work_order_id BIGINT, batch_no VARCHAR(64), inspection_type VARCHAR(16),
    sample_qty DECIMAL(18,4), result VARCHAR(16), inspector_id BIGINT, inspected_at TIMESTAMP, reviewer_id BIGINT,
    concession_approver_id BIGINT, concession_reason VARCHAR(500), reinspect_of BIGINT,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'CREATED',
    CONSTRAINT uk_qa_inspection_order_doc_no UNIQUE (tenant_id, doc_no)
);
CREATE TABLE IF NOT EXISTS qa_inspection_item (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    inspection_order_id BIGINT NOT NULL, item_name VARCHAR(128) NOT NULL, spec VARCHAR(256), measured_value VARCHAR(128),
    upper_value DECIMAL(18,4), lower_value DECIMAL(18,4), unit VARCHAR(32), method VARCHAR(128), judgement VARCHAR(8),
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'ACTIVE'
);
CREATE TABLE IF NOT EXISTS qa_ncr (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    inspection_order_id BIGINT, source_type VARCHAR(16), defect_code VARCHAR(64) NOT NULL, description VARCHAR(1000),
    qty DECIMAL(18,4), disposition VARCHAR(16), reviewer_id BIGINT, reviewed_at TIMESTAMP,
    reinspection_order_id BIGINT, rework_task_id BIGINT,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'OPEN',
    CONSTRAINT uk_qa_ncr_doc_no UNIQUE (tenant_id, doc_no)
);

-- V12 领料发料单
CREATE TABLE IF NOT EXISTS wo_material_issue (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    work_order_id BIGINT NOT NULL, work_order_doc_no VARCHAR(32), issue_time TIMESTAMP, issued_by BIGINT,
    reverse_time TIMESTAMP, reversed_by BIGINT,
    issue_type VARCHAR(16) DEFAULT 'MANUAL', source_task_id BIGINT,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'DRAFT'
);
CREATE TABLE IF NOT EXISTS wo_material_issue_line (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    issue_id BIGINT NOT NULL, line_no INT NOT NULL, material_id BIGINT NOT NULL, material_code VARCHAR(64),
    required_qty DECIMAL(18,4), issue_qty DECIMAL(18,4) NOT NULL, returned_qty DECIMAL(18,4) DEFAULT 0,
    batch_id BIGINT, batch_no VARCHAR(64),
    operation_task_id BIGINT,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'DRAFT'
);

-- V13 物料主数据缓存
CREATE TABLE IF NOT EXISTS md_material (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0,
    erp_material_id BIGINT NOT NULL, code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL,
    category VARCHAR(64), unit VARCHAR(32), spec VARCHAR(255),
    purchase_price DECIMAL(18,4), sale_price DECIMAL(18,4),
    erp_updated_time TIMESTAMP, sync_time TIMESTAMP,
    doc_no VARCHAR(32), status VARCHAR(16), version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_md_material_erp_test ON md_material (tenant_id, erp_material_id, deleted);

-- V16 制造 BOM
CREATE TABLE IF NOT EXISTS base_bom (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL, bom_version VARCHAR(32) NOT NULL,
    product_material_id BIGINT NOT NULL, base_qty DECIMAL(18,4) NOT NULL DEFAULT 1, routing_id BIGINT,
    status VARCHAR(16) DEFAULT 'DRAFT',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_base_bom_code_test ON base_bom (tenant_id, code, bom_version, deleted);
CREATE TABLE IF NOT EXISTS base_bom_line (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    bom_id BIGINT NOT NULL, line_no INT NOT NULL, component_material_id BIGINT NOT NULL,
    qty_per DECIMAL(18,4) NOT NULL, loss_rate DECIMAL(6,4) DEFAULT 0, is_key BOOLEAN DEFAULT FALSE,
    backflush BOOLEAN DEFAULT FALSE, operation_seq INT,
    unit VARCHAR(32), status VARCHAR(16) DEFAULT 'DRAFT',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_base_bom_line_comp_test ON base_bom_line (bom_id, component_material_id, deleted);
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS bom_id BIGINT;
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS parent_order_id BIGINT;
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS root_order_id BIGINT;
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS bom_level INT DEFAULT 0;

CREATE TABLE IF NOT EXISTS wo_backflush (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    work_order_id BIGINT NOT NULL, work_order_doc_no VARCHAR(32), task_id BIGINT NOT NULL, report_id BIGINT NOT NULL,
    issue_id BIGINT, status VARCHAR(16) NOT NULL, message VARCHAR(500),
    supplemented_qty DECIMAL(18,4) DEFAULT 0, last_supplement_time TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS wo_material_return (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    work_order_id BIGINT NOT NULL, work_order_doc_no VARCHAR(32), issue_id BIGINT NOT NULL, issue_doc_no VARCHAR(32),
    return_time TIMESTAMP, returned_by BIGINT, status VARCHAR(16) DEFAULT 'RETURNED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS wo_material_return_line (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    return_id BIGINT NOT NULL, line_no INT NOT NULL, issue_line_id BIGINT NOT NULL,
    material_id BIGINT, material_code VARCHAR(64), batch_id BIGINT, batch_no VARCHAR(64), qty DECIMAL(18,4) NOT NULL,
    status VARCHAR(16) DEFAULT 'RETURNED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

-- V21 采集网关
CREATE TABLE IF NOT EXISTS md_collector_device (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED', app_key VARCHAR(64) NOT NULL, secret_enc VARCHAR(512) NOT NULL,
    equipment_id BIGINT NOT NULL, station_id BIGINT, batch_size INT DEFAULT 10, flush_seconds INT DEFAULT 60,
    last_signal_time TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_md_collector_device_app_key ON md_collector_device (app_key);
CREATE TABLE IF NOT EXISTS dev_signal (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    status VARCHAR(16), device_id BIGINT NOT NULL, app_key VARCHAR(64), signal_id VARCHAR(64) NOT NULL,
    signal_type VARCHAR(16) NOT NULL, qty DECIMAL(18,4), state VARCHAR(16), occurred_at TIMESTAMP, task_id BIGINT,
    process_status VARCHAR(16) DEFAULT 'QUEUED', process_msg VARCHAR(500),
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dev_signal ON dev_signal (tenant_id, device_id, signal_id);
CREATE TABLE IF NOT EXISTS dev_counter (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    status VARCHAR(16), task_id BIGINT NOT NULL, device_id BIGINT,
    pending_qualified DECIMAL(18,4) DEFAULT 0, pending_scrap DECIMAL(18,4) DEFAULT 0,
    first_signal_time TIMESTAMP, last_flush_time TIMESTAMP, fail_count INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dev_counter_task ON dev_counter (tenant_id, task_id);

-- V22 设备状态区间（H2 不支持部分唯一索引，唯一性由代码保证）
CREATE TABLE IF NOT EXISTS dev_state_span (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    equipment_id BIGINT NOT NULL, state VARCHAR(16) NOT NULL,
    start_time TIMESTAMP NOT NULL, end_time TIMESTAMP, source VARCHAR(16) DEFAULT 'SIGNAL',
    status VARCHAR(16),
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_dev_state_span_eq ON dev_state_span (tenant_id, equipment_id, start_time);

-- V25 净需求推送采购申请的批次记录
CREATE TABLE IF NOT EXISTS req_purchase_push (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'PENDING', external_no VARCHAR(64), erp_biz_no VARCHAR(32), erp_status VARCHAR(16),
    line_count INT DEFAULT 0, total_amount DECIMAL(18,4) DEFAULT 0, error_msg VARCHAR(500),
    payload_json TEXT, requested_by BIGINT,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_req_purchase_push_doc_no ON req_purchase_push (tenant_id, doc_no);
