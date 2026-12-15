-- V10: 报表分析模块菜单权限（车间看板 / OEE / SPC）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
    (60, 0,  '报表分析',  'rpt:manage', 'MENU', '/report',        6),
    (61, 60, '车间看板',  'rpt:board',  'MENU', '/report/board',  1),
    (62, 60, 'OEE 分析',  'rpt:oee',    'MENU', '/report/oee',    2),
    (63, 60, 'SPC 控制图', 'rpt:spc',   'MENU', '/report/spc',    3);

-- 超级管理员角色绑定新权限
INSERT INTO sys_role_permission (id, role_id, permission_id, created_time) VALUES
    (70060, 1, 60, CURRENT_TIMESTAMP),
    (70061, 1, 61, CURRENT_TIMESTAMP),
    (70062, 1, 62, CURRENT_TIMESTAMP),
    (70063, 1, 63, CURRENT_TIMESTAMP);
