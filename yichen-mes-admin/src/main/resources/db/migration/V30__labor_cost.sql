-- M22-C-1 人工成本：工序费率 + 工单人工归集
-- 费率挂工序（不建工作中心），空 = 用全局 yichen.mes.cost.default-labor-rate

ALTER TABLE base_operation ADD COLUMN labor_rate DECIMAL(18,4);
COMMENT ON COLUMN base_operation.labor_rate IS '人工费率（元/小时）；空 = 取全局默认 default-labor-rate，都为 0 则该工序不计人工';

ALTER TABLE wo_order ADD COLUMN labor_cost_amount DECIMAL(18,4);
COMMENT ON COLUMN wo_order.labor_cost_amount IS '工单人工成本（Σ 报工工时/60 × 工序费率，完工入库时回写）';

ALTER TABLE wo_order ADD COLUMN labor_minutes INTEGER;
COMMENT ON COLUMN wo_order.labor_minutes IS '工单累计有效报工工时（分钟，与 labor_cost_amount 同口径，便于对账）';
