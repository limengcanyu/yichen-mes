-- ============================================
-- V2: RBAC 初始化数据（MES 权限树）
-- 表结构已在 V1 建立，这里只插入种子数据
-- ============================================

-- 初始权限树（MES 场景）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(10, 0,  '系统管理', 'sys:manage',     'MENU', '/system',        1),
(11, 10, '用户管理', 'sys:user',       'MENU', '/system/users',  1),
(12, 10, '角色管理', 'sys:role',       'MENU', '/system/roles',  2),
(13, 10, '组织架构', 'sys:org',        'MENU', '/system/orgs',   3),
(20, 0,  '基础建模', 'base:manage',    'MENU', '/base',          2),
(21, 20, '工厂模型', 'base:factory',   'MENU', '/base/factory',  1),
(22, 20, '工艺路线', 'base:routing',   'MENU', '/base/routing',  2),
(30, 0,  '生产执行', 'exe:manage',     'MENU', '/execution',     3),
(31, 30, '工单管理', 'exe:workorder',  'MENU', '/execution/wo',  1),
(40, 0,  '质量管理', 'qua:manage',     'MENU', '/quality',       4),
(41, 40, '检验管理', 'qua:inspection', 'MENU', '/quality/inspection', 1),
(50, 0,  '追溯看板', 'tra:manage',     'MENU', '/trace',         5);

-- 初始化租户 1 的超级管理员角色
INSERT INTO sys_role (id, tenant_id, name, code, status, remark)
VALUES (1, 1, '超级管理员', 'ADMIN', 'ENABLED', '拥有全部权限');

-- 超级管理员绑定全部权限
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 1000 + p.id, 1, p.id FROM sys_permission p WHERE p.deleted = FALSE;
