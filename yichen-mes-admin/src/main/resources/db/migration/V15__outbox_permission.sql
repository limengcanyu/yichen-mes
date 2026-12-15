-- V15: Outbox 运维页（事件投递）菜单权限
-- MES 只有菜单级权限（后端无 @PreAuthorize），故只种 sys_permission + ADMIN 绑定

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 14, 10, '事件投递', 'sys:outbox', 'MENU', '/system/outbox', 4
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 14);

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
SELECT 70064, 1, 14, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_role_permission WHERE id = 70064);
