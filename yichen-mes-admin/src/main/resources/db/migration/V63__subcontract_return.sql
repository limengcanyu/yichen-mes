-- ============================================
-- M121 委外退料：下发台账补「已退量」镜像列
--
-- 委外退料的真值在 ERP（SCT 退货单 + 组件 returned_qty），MES 只是镜像：
--   returned_qty = 该委外单在 MES 侧累计退给供应商的组件数量之和。
-- 页面上「可退量」优先显示 ERP 回读的 returnable_qty（M121 开放视图新增），
-- 读不到时才退回本地「已发 − 已退」（ERP 不可用时页面不至于一片空白）。
--
-- 只加一列，不建新表：退料单据本身仍是既有 wo_material_return（复用领料单退料入口，设计 D1）。
-- ============================================

ALTER TABLE wo_subcontract_dispatch
    ADD COLUMN IF NOT EXISTS returned_qty DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN wo_subcontract_dispatch.returned_qty IS 'M121 累计退给供应商的组件数量（ERP 委外退货单的镜像，真值在 ERP）';
