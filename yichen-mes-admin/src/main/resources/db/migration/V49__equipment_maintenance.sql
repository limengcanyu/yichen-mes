-- M38 设备保养计划与任务（预防性维护）
-- 设计见 docs/equipment-maintenance-design.md：到期日派生不落库、任务不预生成、
-- 开工把设备置 MAINTENANCE 并落 reason_code=PM 的计划停机区间（OEE 里从可用时间扣除）。
-- 只建表 + 权限，不灌业务数据。

CREATE TABLE base_maint_plan (
  id             BIGINT PRIMARY KEY,
  tenant_id      BIGINT NOT NULL DEFAULT 0,
  doc_no         VARCHAR(32),
  version        INTEGER DEFAULT 0,
  status         VARCHAR(16) DEFAULT 'ENABLED',
  equipment_id   BIGINT NOT NULL,
  name           VARCHAR(64) NOT NULL,
  cycle_days     INTEGER NOT NULL,
  advance_days   INTEGER NOT NULL DEFAULT 7,
  start_date     DATE NOT NULL,
  last_done_date DATE,
  created_by     BIGINT,
  created_time   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by     BIGINT,
  updated_time   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted        BOOLEAN DEFAULT FALSE,
  remark         VARCHAR(500),
  CONSTRAINT ck_maint_plan_cycle CHECK (cycle_days >= 1),
  CONSTRAINT ck_maint_plan_advance CHECK (advance_days >= 0 AND advance_days <= cycle_days)
);
CREATE INDEX idx_maint_plan_eq ON base_maint_plan(tenant_id, equipment_id) WHERE deleted = FALSE;

COMMENT ON TABLE base_maint_plan IS '设备保养计划（时间基预防性维护）：下次到期 = (last_done_date ?: start_date) + cycle_days，派生不落库';
COMMENT ON COLUMN base_maint_plan.cycle_days IS '保养周期（天），>=1';
COMMENT ON COLUMN base_maint_plan.advance_days IS '提前多少天进入「即将到期」，0..cycle_days，默认 7';
COMMENT ON COLUMN base_maint_plan.start_date IS '计划生效日：从未完成过时用它推算首次到期';
COMMENT ON COLUMN base_maint_plan.last_done_date IS '最近一次完成日，保养任务完成时回写';

CREATE TABLE base_maint_task (
  id           BIGINT PRIMARY KEY,
  tenant_id    BIGINT NOT NULL DEFAULT 0,
  doc_no       VARCHAR(32) NOT NULL,
  version      INTEGER DEFAULT 0,
  status       VARCHAR(16) NOT NULL DEFAULT 'OPEN',
  plan_id      BIGINT,
  plan_name    VARCHAR(64),
  equipment_id BIGINT NOT NULL,
  title        VARCHAR(128) NOT NULL,
  task_type    VARCHAR(16) NOT NULL DEFAULT 'PREVENTIVE',
  due_date     DATE,
  plan_date    DATE,
  prev_state   VARCHAR(16),
  started_at   TIMESTAMP,
  finished_at  TIMESTAMP,
  result       VARCHAR(500),
  created_by   BIGINT,
  created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by   BIGINT,
  updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted      BOOLEAN DEFAULT FALSE,
  remark       VARCHAR(500),
  CONSTRAINT ck_maint_task_type CHECK (task_type IN ('PREVENTIVE', 'CORRECTIVE'))
);
CREATE INDEX idx_maint_task_eq ON base_maint_task(tenant_id, equipment_id, plan_date DESC);
-- 同一计划、同一次到期，最多一张在途任务（取消/完成后可再生成）
CREATE UNIQUE INDEX uk_maint_task_open ON base_maint_task(tenant_id, plan_id, due_date)
  WHERE status IN ('OPEN', 'IN_PROGRESS') AND deleted = FALSE AND plan_id IS NOT NULL;

COMMENT ON TABLE base_maint_task IS '设备保养任务：开工置设备 MAINTENANCE + 落 reason_code=PM 的计划停机区间；完成回写计划 last_done_date';
COMMENT ON COLUMN base_maint_task.plan_id IS '空=临时维修（不影响任何计划）；非空=来自保养计划';
COMMENT ON COLUMN base_maint_task.plan_name IS '计划名称快照：计划改名/删除后任务仍能自解释';
COMMENT ON COLUMN base_maint_task.due_date IS '生成时快照的到期日（之后改计划周期不影响已生成任务）';
COMMENT ON COLUMN base_maint_task.prev_state IS '开工前设备状态；完成时仅当设备仍是 MAINTENANCE 才还原';

-- reason_code 语义扩展：M45 起 MAINTENANCE 区间固定带 PM（计划保养），不再只有 DOWN 允许补录
COMMENT ON COLUMN dev_state_span.reason_code IS '停机原因编码：DOWN 区间人工补录；MAINTENANCE 区间固定 PM（计划保养，planned=TRUE）';

-- 权限：设备保养（动态取号，禁止写死 id；见 AGENTS 坑 48/56）
INSERT INTO sys_permission (id, name, code, type, parent_id, path, sort_no, status)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       '设备保养', 'base:maint', 'MENU',
       COALESCE((SELECT id FROM sys_permission WHERE code = 'base:manage' AND deleted = FALSE), 0),
       '/base/maint-plans', 60, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:maint' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id, CURRENT_TIMESTAMP
FROM sys_permission p
WHERE p.code = 'base:maint' AND p.deleted = FALSE
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
