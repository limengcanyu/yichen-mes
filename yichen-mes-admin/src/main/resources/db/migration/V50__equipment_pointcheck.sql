-- M39 设备点检（点检模板 + 点检项目 + 点检单 + 点检结果行）
-- 设计见 docs/equipment-pointcheck-design.md：结果三值 OK/NG/NA、不做数值上下限；
-- 点检单 DRAFT→SUBMITTED 单向、项目名/判据快照进结果行；NG 一键转 M38 的 CORRECTIVE 维修任务。
-- 同批修 M38 单号隐患（点检草稿可删，count+1 会让序号回退撞号）：给两张单据表加 doc_no 唯一索引，
-- 生成逻辑改「含已逻辑删除取 max」（见 AGENTS 坑 17）。

CREATE TABLE base_check_template (
  id           BIGINT PRIMARY KEY,
  tenant_id    BIGINT NOT NULL DEFAULT 0,
  doc_no       VARCHAR(32),
  version      INTEGER DEFAULT 0,
  status       VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
  equipment_id BIGINT NOT NULL,
  name         VARCHAR(64) NOT NULL,
  shift_code   VARCHAR(16),
  created_by   BIGINT,
  created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by   BIGINT,
  updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted      BOOLEAN DEFAULT FALSE,
  remark       VARCHAR(500),
  CONSTRAINT ck_check_tpl_status CHECK (status IN ('ENABLED', 'DISABLED'))
);
CREATE UNIQUE INDEX uk_check_tpl_name ON base_check_template(tenant_id, equipment_id, name) WHERE deleted = FALSE;
CREATE INDEX idx_check_tpl_eq ON base_check_template(tenant_id, equipment_id);

COMMENT ON TABLE base_check_template IS '设备点检模板（一台设备可多套，如班前/周末点检）';
COMMENT ON COLUMN base_check_template.shift_code IS '默认班次（可空：不排班的厂一天一张点检单）';
COMMENT ON COLUMN base_check_template.status IS 'ENABLED 可生成点检单；DISABLED 停用后历史单仍可查';

CREATE TABLE base_check_item (
  id          BIGINT PRIMARY KEY,
  tenant_id   BIGINT NOT NULL DEFAULT 0,
  doc_no      VARCHAR(32),                 -- 明细行不用单号/状态，列存在只因实体继承 BaseEntity（AGENTS 坑 15）
  status      VARCHAR(16),
  version     INTEGER DEFAULT 0,
  template_id BIGINT NOT NULL,
  seq         INTEGER NOT NULL,
  name        VARCHAR(64) NOT NULL,
  standard    VARCHAR(200),
  method      VARCHAR(16),
  required    BOOLEAN NOT NULL DEFAULT TRUE,
  created_by  BIGINT,
  created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by  BIGINT,
  updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted     BOOLEAN DEFAULT FALSE,
  remark      VARCHAR(500)
);
CREATE UNIQUE INDEX uk_check_item_seq ON base_check_item(tenant_id, template_id, seq) WHERE deleted = FALSE;
CREATE INDEX idx_check_item_tpl ON base_check_item(tenant_id, template_id);

COMMENT ON TABLE base_check_item IS '点检项目：只有文字判据（standard），不做数值上下限（那是 SPC 的活）';
COMMENT ON COLUMN base_check_item.method IS '点检方法：目视 / 手感 / 听音 / 量具';
COMMENT ON COLUMN base_check_item.required IS '必检项：提交时必须有结果（OK/NG/NA 都算填了）';

CREATE TABLE base_check_sheet (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL DEFAULT 0,
  doc_no        VARCHAR(32) NOT NULL,
  version       INTEGER DEFAULT 0,
  status        VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
  equipment_id  BIGINT NOT NULL,
  template_id   BIGINT,
  template_name VARCHAR(64),
  check_date    DATE NOT NULL,
  shift_code    VARCHAR(16),
  submitted_at  TIMESTAMP,
  ng_count      INTEGER NOT NULL DEFAULT 0,
  created_by    BIGINT,
  created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by    BIGINT,
  updated_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted       BOOLEAN DEFAULT FALSE,
  remark        VARCHAR(500),
  CONSTRAINT ck_check_sheet_status CHECK (status IN ('DRAFT', 'SUBMITTED'))
);
CREATE UNIQUE INDEX uk_check_sheet_doc_no ON base_check_sheet(tenant_id, doc_no);
-- 同设备同日期同班次只允许一张点检单；COALESCE 把 NULL 班次归并成空串，否则 PG 唯一索引对 NULL 不生效
CREATE UNIQUE INDEX uk_check_sheet_one_per_shift
  ON base_check_sheet(tenant_id, equipment_id, check_date, COALESCE(shift_code, ''))
  WHERE deleted = FALSE;
CREATE INDEX idx_check_sheet_eq ON base_check_sheet(tenant_id, equipment_id, check_date DESC);

COMMENT ON TABLE base_check_sheet IS '设备点检单：DRAFT 可改可删，SUBMITTED 不可改（点检的价值是「当时看到什么」）';
COMMENT ON COLUMN base_check_sheet.template_name IS '模板名称快照：模板改名/删除后单据仍能自解释';
COMMENT ON COLUMN base_check_sheet.ng_count IS '提交时算好的 NG 项数，列表筛选与「只看 NG 未处理」直接用';

CREATE TABLE base_check_result (
  id              BIGINT PRIMARY KEY,
  tenant_id       BIGINT NOT NULL DEFAULT 0,
  doc_no          VARCHAR(32),             -- 同 base_check_item：只为 BaseEntity 映射（AGENTS 坑 15）
  status          VARCHAR(16),
  version         INTEGER DEFAULT 0,
  sheet_id        BIGINT NOT NULL,
  item_id         BIGINT,
  seq             INTEGER NOT NULL,
  item_name       VARCHAR(64) NOT NULL,
  standard        VARCHAR(200),
  required        BOOLEAN NOT NULL DEFAULT TRUE,
  result          VARCHAR(8),
  handled_task_id BIGINT,
  handled_task_no VARCHAR(32),
  created_by      BIGINT,
  created_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by      BIGINT,
  updated_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted         BOOLEAN DEFAULT FALSE,
  remark          VARCHAR(500),
  CONSTRAINT ck_check_result_value CHECK (result IS NULL OR result IN ('OK', 'NG', 'NA'))
);
CREATE INDEX idx_check_result_sheet ON base_check_result(tenant_id, sheet_id, seq);

COMMENT ON TABLE base_check_result IS '点检结果行：项目名/判据/必检位为生成时快照；NG 转维修任务后回写 handled_task_*';
COMMENT ON COLUMN base_check_result.result IS 'OK 正常 / NG 异常 / NA 不适用，NULL=未填';
COMMENT ON COLUMN base_check_result.handled_task_id IS 'NG 转出的维修任务 id（非空=已闭环，不允许重复转）';

-- M38 单号加固：唯一索引 + 生成逻辑改「含已删除取 max」，防止「删掉当天最后一张后序号回退撞号」
CREATE UNIQUE INDEX uk_maint_task_doc_no ON base_maint_task(tenant_id, doc_no);
