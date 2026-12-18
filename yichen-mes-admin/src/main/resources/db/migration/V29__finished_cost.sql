-- M22-B 产成品成本重估（MES 侧）
-- 背景：M22-A 在领料成本没算出来时让 ERP 按默认价暂估入库（好过传 0）。成本事后补齐后，
--       要把「已入账的成品金额」纠正到工单实际材料成本，这叫成本重估（对标 SAP MR22）。
--
--   finished_cost_amount  成品入库成本已按工单材料成本落定的金额；NULL = 仍为默认价暂估
--   finished_inbound_no   对应的 ERP 完工入库单号（MI…），用于回查「重估的是哪张单」
--
-- 只记「已落定」的金额，不记暂估金额：NULL 天然表达「这张工单的成品成本还没算准」，
-- 比再加一个 finished_cost_pending 布尔少一个状态、也不会出现两者矛盾。
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS finished_cost_amount DECIMAL(18,4);
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS finished_inbound_no VARCHAR(64);

COMMENT ON COLUMN wo_order.finished_cost_amount IS
    '完工入库时按工单材料成本落定的金额；NULL 表示按默认价暂估入账（M22-B 会择机重估）';
COMMENT ON COLUMN wo_order.finished_inbound_no IS '对应 ERP 完工入库单号（MI…），重估时回查用';
