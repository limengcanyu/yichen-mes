-- V7: 追溯模块权限补充（V2 已预留 tra:manage，本次补子菜单）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
VALUES (51, 50, '批次追溯', 'tra:batch', 'MENU', '/trace/batch', 1);

-- 超级管理员角色绑定新权限
INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
VALUES (70051, 1, 51, CURRENT_TIMESTAMP);
