-- M19: 退料原因分类（对标 SAP 262 reason for movement / Oracle reason code）
-- 原因落行不落头：一次退料里 A 料料废、B 料超领退回是常态，单头放一个原因必然失真。
ALTER TABLE wo_material_return_line ADD COLUMN IF NOT EXISTS return_reason VARCHAR(32) DEFAULT 'OTHER';

COMMENT ON COLUMN wo_material_return_line.return_reason IS '退料原因：MATERIAL_DEFECT 料废 / PROCESS_CHANGE 工艺变更 / OVER_ISSUE 超领退回 / OTHER 其他';
