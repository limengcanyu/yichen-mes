-- ============================================
-- V1: 易宸 MES 初始表结构
-- 通用字段：id / tenant_id / version / 审计字段 / deleted
-- ============================================

-- 租户表（全局表，不参与租户隔离）
CREATE TABLE sys_tenant (
    id           BIGINT PRIMARY KEY,
    name         VARCHAR(128) NOT NULL,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE sys_tenant IS '租户';

-- 用户表
CREATE TABLE sys_user (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    org_id       BIGINT,
    username     VARCHAR(64) NOT NULL,
    password     VARCHAR(128) NOT NULL,
    real_name    VARCHAR(64),
    mobile       VARCHAR(20),
    email        VARCHAR(128),
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sys_user_username ON sys_user (username) WHERE deleted = FALSE;
COMMENT ON TABLE sys_user IS '系统用户';

-- 组织架构
CREATE TABLE sys_org (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    version      INT DEFAULT 0,
    parent_id    BIGINT,
    name         VARCHAR(128) NOT NULL,
    code         VARCHAR(64),
    sort_no      INT DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
COMMENT ON TABLE sys_org IS '组织架构';

-- 角色
CREATE TABLE sys_role (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    version      INT DEFAULT 0,
    name         VARCHAR(64) NOT NULL,
    code         VARCHAR(64) NOT NULL,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
COMMENT ON TABLE sys_role IS '角色';

-- 权限
CREATE TABLE sys_permission (
    id           BIGINT PRIMARY KEY,
    version      INT DEFAULT 0,
    name         VARCHAR(64) NOT NULL,
    code         VARCHAR(128) NOT NULL,
    type         VARCHAR(16) DEFAULT 'MENU',
    parent_id    BIGINT DEFAULT 0,
    path         VARCHAR(128),
    sort_no      INT DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sys_permission_code ON sys_permission (code) WHERE deleted = FALSE;
COMMENT ON TABLE sys_permission IS '权限（全局表）';

-- 用户角色关联
CREATE TABLE sys_user_role (
    id           BIGINT PRIMARY KEY,
    user_id      BIGINT NOT NULL,
    role_id      BIGINT NOT NULL,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE sys_user_role IS '用户角色关联';

-- 角色权限关联
CREATE TABLE sys_role_permission (
    id           BIGINT PRIMARY KEY,
    role_id      BIGINT NOT NULL,
    permission_id BIGINT NOT NULL,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE sys_role_permission IS '角色权限关联';

-- 默认租户（管理员账号由启动器用 BCrypt 动态创建）
INSERT INTO sys_tenant (id, name) VALUES (1, '默认租户');
