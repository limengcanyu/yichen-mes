-- ============================================
-- V38: MRP 安全库存与时间围栏（M24-D）
-- 安全库存真值在 ERP base_material.safety_stock（V37），这里只是同步镜像
-- 围栏天数落在批次上，重试时沿用，避免同一批次按不同围栏落出不同行
-- ============================================

ALTER TABLE md_material
    ADD COLUMN IF NOT EXISTS safety_stock DECIMAL(18,4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN md_material.safety_stock IS '安全库存（ERP base_material.safety_stock 的同步镜像）：净需求按「毛需求 + 安全库存 − 供给」计算';

ALTER TABLE mrp_release
    ADD COLUMN IF NOT EXISTS fence_days INT NOT NULL DEFAULT 0;

COMMENT ON COLUMN mrp_release.fence_days IS '本次落单使用的时间围栏天数（0 = 不限）：重试不带参数时沿用该值';
