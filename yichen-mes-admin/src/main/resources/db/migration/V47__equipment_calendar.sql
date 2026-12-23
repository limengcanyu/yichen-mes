-- M36-B：设备绑定工作日历（报表 OEE / 损失瀑布的分母从「窗口墙钟」改成「班次可用时间」）
-- 不灌数据：既有设备全部走默认日历；口径变化只来自「窗口 → 班次」，与是否绑定无关。
ALTER TABLE base_equipment ADD COLUMN calendar_id BIGINT;
COMMENT ON COLUMN base_equipment.calendar_id IS '排程/报表用工作日历，空=默认日历（M36-B）';
