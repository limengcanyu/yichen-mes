-- ============================================
-- V59: MRP 自制件生产批量取整（M117）
-- 最小生产量 / 生产舍入倍数的真值在 ERP base_material（M117 V97），这里只是同步镜像
-- 0 = 不设；取整顺序：先按倍数向上取整，再抬到最小生产量
-- ============================================

ALTER TABLE md_material
    ADD COLUMN IF NOT EXISTS min_production_qty DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN md_material.min_production_qty IS
    '最小生产量（ERP base_material.min_production_qty 的同步镜像，对标 SAP MARC-MINLOS）：0 = 不设下限；MRP 自制件建议开工量 = max(向上取整到舍入倍数, 本值)';

ALTER TABLE md_material
    ADD COLUMN IF NOT EXISTS production_rounding DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN md_material.production_rounding IS
    '生产舍入倍数（ERP base_material.production_rounding 的同步镜像，对标 SAP MARC-LOSFX）：0 = 不取整；取整在抬到最小生产量之前';
