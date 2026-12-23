-- M40 设备备件领用：保养/维修耗用备件的出库单
-- 设计见 docs/equipment-spare-parts-design.md：库存权威只在 ERP，MES 只记「谁在哪台设备上用了什么、多少钱」；
-- 出库逐行同步调 ERP（幂等键 SP:单号:行号），行级 issued 标记 + 行级成本；部分成功是正常结局。

CREATE TABLE base_spare_issue (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL DEFAULT 0,
  doc_no        VARCHAR(32) NOT NULL,
  version       INTEGER DEFAULT 0,
  status        VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
  equipment_id  BIGINT NOT NULL,
  maint_task_id BIGINT,
  maint_task_no VARCHAR(32),
  issued_at     TIMESTAMP,
  total_amount  DECIMAL(18,4),
  created_by    BIGINT,
  created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by    BIGINT,
  updated_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted       BOOLEAN DEFAULT FALSE,
  remark        VARCHAR(500),
  CONSTRAINT ck_spare_issue_status CHECK (status IN ('DRAFT', 'ISSUED'))
);
CREATE UNIQUE INDEX uk_spare_issue_doc_no ON base_spare_issue(tenant_id, doc_no);
CREATE INDEX idx_spare_issue_eq ON base_spare_issue(tenant_id, equipment_id, created_time DESC);
CREATE INDEX idx_spare_issue_task ON base_spare_issue(tenant_id, maint_task_id);

COMMENT ON TABLE base_spare_issue IS '设备备件领用单：DRAFT 可改可删（未出库时），ISSUED 不可改；库存只在 ERP 变动';
COMMENT ON COLUMN base_spare_issue.status IS 'DRAFT 未出库 / ISSUED 全部行已出库';
COMMENT ON COLUMN base_spare_issue.maint_task_no IS '保养任务单号快照（任务改名/删除后单据仍能自解释）';
COMMENT ON COLUMN base_spare_issue.total_amount IS 'Σ 已出库行 cost_amount（ERP 返回的加权金额，不自己乘单价）';

CREATE TABLE base_spare_issue_line (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL DEFAULT 0,
  doc_no        VARCHAR(32),      -- 明细行不用单号/状态，列存在只因继承 BaseEntity（AGENTS 坑 133）
  status        VARCHAR(16),
  version       INTEGER DEFAULT 0,
  issue_id      BIGINT NOT NULL,
  line_no       INTEGER NOT NULL,
  material_id   BIGINT NOT NULL,  -- ERP base_material.id
  material_code VARCHAR(64),
  material_name VARCHAR(128),
  unit          VARCHAR(16),
  quantity      DECIMAL(18,4) NOT NULL,
  issued        BOOLEAN NOT NULL DEFAULT FALSE,
  unit_cost     DECIMAL(18,4),
  cost_amount   DECIMAL(18,4),
  erp_biz_no    VARCHAR(64),
  created_by    BIGINT,
  created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by    BIGINT,
  updated_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted       BOOLEAN DEFAULT FALSE,
  remark        VARCHAR(500),
  CONSTRAINT ck_spare_line_qty CHECK (quantity > 0)
);
CREATE UNIQUE INDEX uk_spare_line_no ON base_spare_issue_line(tenant_id, issue_id, line_no) WHERE deleted = FALSE;
CREATE INDEX idx_spare_line_issue ON base_spare_issue_line(tenant_id, issue_id);

COMMENT ON TABLE base_spare_issue_line IS '备件领用明细：物料编码/名称/单位为快照；issued=true 后金额与 erp_biz_no 才有值';
COMMENT ON COLUMN base_spare_issue_line.issued IS '行级出库标记：部分成功时只有成功行为 true，重试只调未出库行';
COMMENT ON COLUMN base_spare_issue_line.cost_amount IS 'ERP 返回的本笔成本总额（跨批为加权口径，不自己乘单价）';
