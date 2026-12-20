-- ============================================
-- V39: 物料采购提前期镜像（M24-G）
-- 真值在 ERP base_material.lead_time_days（V24）：0 = 未维护，不是「当天到货」
-- NOT NULL DEFAULT 0 与 safety_stock 同构：null 统一归 0，避免 updateById 跳过 null 导致旧值残留
-- ============================================

ALTER TABLE md_material
    ADD COLUMN IF NOT EXISTS lead_time_days INT NOT NULL DEFAULT 0;

COMMENT ON COLUMN md_material.lead_time_days IS
    '采购提前期天数（ERP base_material.lead_time_days 的同步镜像）：0 = 未维护，不推算建议下单日';
