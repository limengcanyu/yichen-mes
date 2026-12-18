-- ============================================
-- V32: 规则排程（APS 一期）
-- 工作日历 + 工位日历 + 工序首选工位 + 排程方案（预览/应用）+ 工序任务计划时间
-- 设计见 docs/aps-scheduling-design.md
-- ============================================

-- 工作日历：work_days 为 7 位字符串（周一→周日，1=上班），day_start 为 'HH:mm'，day_minutes 为该日可用分钟数
CREATE TABLE base_calendar (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    code         VARCHAR(64) NOT NULL,
    name         VARCHAR(128) NOT NULL,
    work_days    CHAR(7) NOT NULL DEFAULT '1111100',
    day_start    VARCHAR(5) NOT NULL DEFAULT '08:00',
    day_minutes  INT NOT NULL DEFAULT 480,
    is_default   BOOLEAN NOT NULL DEFAULT FALSE,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_calendar_code ON base_calendar (tenant_id, code) WHERE deleted = FALSE;
COMMENT ON TABLE base_calendar IS '工作日历（APS 产能时间基准）';

-- 交期（要求完工日）与「计划完工时间」分开：排程只回写计划开始/结束，不允许覆盖交期，
-- 否则第二次排程的 EDD 依据就变成自己上次排出来的时间，越排越松。
ALTER TABLE wo_order ADD COLUMN due_time TIMESTAMP;
COMMENT ON COLUMN wo_order.due_time IS '交期（要求完工日），排程 EDD 依据；空时退回 plan_end_time';

ALTER TABLE base_station ADD COLUMN calendar_id BIGINT;
COMMENT ON COLUMN base_station.calendar_id IS '排程用工作日历，空 = 默认日历';

ALTER TABLE base_operation ADD COLUMN default_station_id BIGINT;
COMMENT ON COLUMN base_operation.default_station_id IS '排程首选工位，空 = 按 station_type 匹配';

-- 工序任务的计划时间（实际时间用 started_at / finished_at）
ALTER TABLE wo_operation_task ADD COLUMN plan_start_time TIMESTAMP;
ALTER TABLE wo_operation_task ADD COLUMN plan_end_time TIMESTAMP;

-- 排程方案：预览先落 PREVIEW，确认后 APPLIED，被新方案取代后 SUPERSEDED
CREATE TABLE wo_schedule_plan (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32) NOT NULL,
    version      INT DEFAULT 0,
    anchor_time  TIMESTAMP NOT NULL,
    plan_status  VARCHAR(16) NOT NULL DEFAULT 'PREVIEW',
    order_count  INT NOT NULL DEFAULT 0,
    item_count   INT NOT NULL DEFAULT 0,
    status       VARCHAR(16),
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_wo_schedule_plan_doc_no ON wo_schedule_plan (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_wo_schedule_plan_status ON wo_schedule_plan (tenant_id, plan_status, created_time DESC);
COMMENT ON TABLE wo_schedule_plan IS '排程方案头（APS 一期）';

CREATE TABLE wo_schedule_plan_item (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT NOT NULL DEFAULT 0,
    doc_no          VARCHAR(32),
    version         INT DEFAULT 0,
    plan_id         BIGINT NOT NULL,
    work_order_id   BIGINT NOT NULL,
    seq             INT NOT NULL,
    operation_id    BIGINT NOT NULL,
    station_id      BIGINT,
    plan_start_time TIMESTAMP,
    plan_end_time   TIMESTAMP,
    -- 交期快照：apply 会改写工单的 plan_end_time，方案单若不快照交期，
    -- 事后回看就会把「计划完工」当成交期（自己跟自己比，永远按期）
    due_time        TIMESTAMP,
    item_status     VARCHAR(16) NOT NULL DEFAULT 'SCHEDULED',
    status          VARCHAR(16),
    message         VARCHAR(200),
    created_by      BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN DEFAULT FALSE,
    remark          VARCHAR(500)
);
CREATE INDEX idx_wo_schedule_item_plan ON wo_schedule_plan_item (plan_id, work_order_id, seq);
CREATE INDEX idx_wo_schedule_item_order ON wo_schedule_plan_item (work_order_id);
COMMENT ON TABLE wo_schedule_plan_item IS '排程方案明细（工单 × 工序 的计划时间）';

-- 菜单：生产执行 → 生产排程
INSERT INTO sys_permission (id, name, code, type, parent_id, path, sort_no, status)
SELECT 66, '生产排程', 'exe:aps', 'MENU', 30, '/execution/aps', 3, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 66 OR code = 'exe:aps');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 70066, 1, 66
WHERE NOT EXISTS (SELECT 1 FROM sys_role_permission WHERE id = 70066 OR (role_id = 1 AND permission_id = 66));

-- 菜单：基础建模 → 工作日历
INSERT INTO sys_permission (id, name, code, type, parent_id, path, sort_no, status)
SELECT 67, '工作日历', 'base:calendar', 'MENU', 20, '/base/calendars', 4, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 67 OR code = 'base:calendar');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 70067, 1, 67
WHERE NOT EXISTS (SELECT 1 FROM sys_role_permission WHERE id = 70067 OR (role_id = 1 AND permission_id = 67));
