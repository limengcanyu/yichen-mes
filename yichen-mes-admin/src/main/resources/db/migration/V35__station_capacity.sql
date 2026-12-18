-- APS-3B 工位并行产能：一台工位同时能加工几件（对标 Odoo mrp.workcenter.capacity / SAP 工作中心能力数量）
-- 默认 1 = 串行，存量工位行为与 APS-1/2 完全一致
ALTER TABLE base_station ADD COLUMN capacity INT NOT NULL DEFAULT 1;
ALTER TABLE base_station ADD CONSTRAINT ck_base_station_capacity CHECK (capacity >= 1);
COMMENT ON COLUMN base_station.capacity IS '并行产能：同一工位可同时加工的件数，1 = 串行';
