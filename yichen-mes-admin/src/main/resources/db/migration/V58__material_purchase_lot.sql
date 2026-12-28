-- ============================================
-- V58: MRP 批量取整（M115）
-- 最小起订量 / 整箱倍数的真值在 ERP base_material（M114 V96），这里只是同步镜像
-- 0 = 不设；取整顺序：先按倍数向上取整，再抬到最小起订量
-- ============================================

ALTER TABLE md_material
    ADD COLUMN IF NOT EXISTS min_order_qty DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN md_material.min_order_qty IS
    '最小起订量（ERP base_material.min_order_qty 的同步镜像，对标 SAP MARC-MINBM）：0 = 不设下限；MRP 建议下单量 = max(向上取整到倍数, 起订量)';

ALTER TABLE md_material
    ADD COLUMN IF NOT EXISTS order_multiple DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN md_material.order_multiple IS
    '整箱倍数（ERP base_material.order_multiple 的同步镜像，对标 SAP MARC-BSTRF）：0 = 不取整；取整在抬到最小起订量之前';
