-- M21-B 领料成本落库
-- 金额只来自 ERP 过账回传（M21-A 起出库/入库响应带 unitCost/costAmount）：
--   issued_cost_amount   已发成本 = ERP 出库 costAmount（一行只出库一次，覆盖写）
--   returned_cost_amount 已退成本 = ERP 退料入库 costAmount（同一原领料行可分次退，累加）
-- 历史单金额为 0 且 issue_qty > 0 → 视图判定"未回填"，不当作零成本。
ALTER TABLE wo_material_issue_line ADD COLUMN IF NOT EXISTS issued_cost_amount DECIMAL(18,4) DEFAULT 0;
ALTER TABLE wo_material_issue_line ADD COLUMN IF NOT EXISTS returned_cost_amount DECIMAL(18,4) DEFAULT 0;
