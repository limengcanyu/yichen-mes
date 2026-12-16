-- V16: 制造 BOM（头 + 行）、工单引用 BOM、菜单权限（base:bom）
-- 设计见 docs/bom-design.md

CREATE TABLE base_bom (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT NOT NULL DEFAULT 0,
    doc_no              VARCHAR(32),
    version             INT DEFAULT 0,
    code                VARCHAR(64) NOT NULL,
    name                VARCHAR(128) NOT NULL,
    bom_version         VARCHAR(32) NOT NULL,
    product_material_id BIGINT NOT NULL,
    base_qty            DECIMAL(18,4) NOT NULL DEFAULT 1,
    routing_id          BIGINT,
    status              VARCHAR(16) DEFAULT 'DRAFT',
    created_by          BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN DEFAULT FALSE,
    remark              VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_bom_code ON base_bom (tenant_id, code, bom_version) WHERE deleted = FALSE;
-- 同一产品只允许一个生效 BOM，库层兜住并发发布
CREATE UNIQUE INDEX uk_base_bom_active ON base_bom (tenant_id, product_material_id) WHERE status = 'ACTIVE' AND deleted = FALSE;
CREATE INDEX idx_base_bom_product ON base_bom (tenant_id, product_material_id);
COMMENT ON TABLE base_bom IS '制造 BOM 头';
COMMENT ON COLUMN base_bom.base_qty IS '基准产出量，用量按“每 1 个基准产出”口径';
COMMENT ON COLUMN base_bom.bom_version IS 'BOM 版本号（与乐观锁 version 区分）';

CREATE TABLE base_bom_line (
    id                    BIGINT PRIMARY KEY,
    tenant_id             BIGINT NOT NULL DEFAULT 0,
    doc_no                VARCHAR(32),
    version               INT DEFAULT 0,
    bom_id                BIGINT NOT NULL,
    line_no               INT NOT NULL,
    component_material_id BIGINT NOT NULL,
    qty_per               DECIMAL(18,4) NOT NULL,
    loss_rate             DECIMAL(6,4) DEFAULT 0,
    is_key                BOOLEAN DEFAULT FALSE,
    unit                  VARCHAR(32),
    status                VARCHAR(16) DEFAULT 'DRAFT',
    created_by            BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by            BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted               BOOLEAN DEFAULT FALSE,
    remark                VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_bom_line_comp ON base_bom_line (bom_id, component_material_id) WHERE deleted = FALSE;
CREATE INDEX idx_base_bom_line_bom ON base_bom_line (bom_id);
COMMENT ON TABLE base_bom_line IS '制造 BOM 行';
COMMENT ON COLUMN base_bom_line.qty_per IS '单位用量：每个基准产出的组件用量';
COMMENT ON COLUMN base_bom_line.loss_rate IS '损耗率 0~1，领料建议按 ×(1+loss_rate) 上浮';

ALTER TABLE wo_order ADD COLUMN bom_id BIGINT;
COMMENT ON COLUMN wo_order.bom_id IS '引用的制造 BOM（发布后不可改，故 id 即确定版本）';

-- 菜单权限（MES 只做菜单级权限，后端无 @PreAuthorize）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 64, 20, '制造 BOM', 'base:bom', 'MENU', '/base/bom', 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 64);

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
SELECT 70065, 1, 64, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_role_permission WHERE id = 70065);
