-- M37：设备 OEE / 可用性目标（趋势页的达标判定基线）
-- 不灌数据：NULL = 未设目标，页面不画目标线、不给默认值（默认值会变成隐性口径）。
ALTER TABLE base_equipment ADD COLUMN oee_target DECIMAL(5, 2);
ALTER TABLE base_equipment ADD COLUMN availability_target DECIMAL(5, 2);
COMMENT ON COLUMN base_equipment.oee_target IS 'OEE 目标（百分比 0~100，空=未设目标，M37）';
COMMENT ON COLUMN base_equipment.availability_target IS '可用性目标（百分比 0~100，空=未设目标，M37）';

ALTER TABLE base_equipment
    ADD CONSTRAINT ck_equipment_oee_target
        CHECK (oee_target IS NULL OR (oee_target > 0 AND oee_target <= 100));
ALTER TABLE base_equipment
    ADD CONSTRAINT ck_equipment_availability_target
        CHECK (availability_target IS NULL OR (availability_target > 0 AND availability_target <= 100));
