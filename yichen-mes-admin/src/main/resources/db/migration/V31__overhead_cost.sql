-- M22-C-2 制造费用：制造费用 = 人工成本 × 附加率（yichen.mes.cost.overhead-rate，默认 0）
-- 基数锁死为人工，不与材料挂钩：车间管理费本质是「人管出来的」，按料分摊会让贵料工单摊走无关费用

ALTER TABLE wo_order ADD COLUMN overhead_cost_amount DECIMAL(18,4);
COMMENT ON COLUMN wo_order.overhead_cost_amount IS '工单制造费用（人工成本 × 附加率，完工入库时回写；0 = 未分摊）';
