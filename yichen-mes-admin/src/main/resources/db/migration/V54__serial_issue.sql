-- V54: M67 领料/退料/报废按序列号指定（原料号 → 成品号闭环）
--
-- 背景：M65 在 ERP 把 SERIAL 物料锁成「出库必须逐件给号」，M66 打通了产出端（完工采号），
-- 但投入端一直断：MES 发料不传号 → ERP 10001 拒 → outbox DEAD；追溯答不出「这台用了哪几个料号」。
--
-- 本迁移只加三列（零新表、零新权限码）：号是单据行的附件信息，不参与任何计算，
-- 权威序列号档案与在库量仍在 ERP（设计 D1/D2）。
--
-- 设计见 docs/serial-issue-design.md

ALTER TABLE wo_material_issue_line  ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE wo_material_return_line ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE wo_material_scrap_line  ADD COLUMN IF NOT EXISTS serial_nos TEXT;

COMMENT ON COLUMN wo_material_issue_line.serial_nos IS 'M67：序列号物料本次发出的号（逗号分隔），个数=issue_qty；批次物料为空';
COMMENT ON COLUMN wo_material_return_line.serial_nos IS 'M67：本次退/冲的号，必须是该领料行已领且未退未废的号';
COMMENT ON COLUMN wo_material_scrap_line.serial_nos IS 'M67：本次报废的号，同一张报废单内一个号只能出现一次';

-- 不新增索引：V12 已有 idx_issue_line_header(issue_id)，追溯按号反查走「先按工单/单据定位行、再在应用层比对号」，
-- 不给 TEXT 列建 GIN（一期数据量小，避免为模糊匹配引入额外索引类型）
