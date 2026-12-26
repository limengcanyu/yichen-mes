-- V55: MES↔ERP 出入库对账看板（M106）
--
-- 两件事：
--   1. sys_outbox.doc_no 上没有索引。M106 起事件写入点会落业务单号（工单号 / 领料单号 / 退料单号），
--      对账按「一批单据号」反查事件，不建索引会全表扫。
--   2. 「报表分析」下新增「ERP 对账」菜单。
--
-- 权限 id 用动态取号而不是写死 70：MES 的 sys_permission id 是人工小整数，写死号段一旦被别人先占，
-- INSERT ... WHERE NOT EXISTS 会静默 0 行、迁移仍记 success，症状是「页面在、接口说没权限」。
-- 单行插入 + 子查询取号是安全的；一条语句插多行才会让每行算出同一个号（撞主键）。

CREATE INDEX IF NOT EXISTS idx_outbox_doc_no ON sys_outbox (tenant_id, doc_no, topic);

COMMENT ON INDEX idx_outbox_doc_no IS 'M106：按业务单号反查 Outbox 事件（MES↔ERP 对账第一层）';

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 60, 'ERP 对账', 'rpt:erp-reconcile', 'MENU',
       '/report/erp-reconcile', 5, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'rpt:erp-reconcile' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_role_permission), 1, p.id, CURRENT_TIMESTAMP
FROM sys_permission p
WHERE p.code = 'rpt:erp-reconcile'
  AND p.deleted = FALSE
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
