-- ============================================
-- M123 领料批次分配只认 ERP 有桶的批次：批次台账补「ERP 桶」标记
--
-- tr_batch 有两类来源（source）：
--   MANUAL —— 期初导入、手工建档、完工入库造出来的本地批次，ERP 可能根本没有这个批号桶；
--   ERP    —— M112 选批弹窗按需从 ERP /inventory/batches 镜像下来的真桶。
--
-- 分配（MaterialConsumePort.allocate）此前只看 status=AVAILABLE + remaining_qty>0 + 未过期，
-- 不看 source，于是 MANUAL 自造批次会被选中 → ERP 按批号精确扣桶报 30001 →
-- M111 降级跨批若总量也不够就 DEAD（真机 MB202612170002：本地 80 件、ERP 只有 14 件）。
--
-- 本列记录「最近一次向 ERP 校验时，这个批号有没有桶」：
--   YES     —— ERP 返回里有该批号（可参与分配）；
--   NO      —— 本地有、ERP 本次没返回（不可参与分配，可停用）；
--   UNKNOWN —— 尚未校验过 / ERP 不可达（按 D4 降级口径处理）。
--
-- 不建新表、不加 CHECK：status 列要容纳新状态 VOID（「ERP 无桶，停用」），
-- status 一直是 varchar(16) 无约束，只需代码认这个值。
-- ============================================

ALTER TABLE tr_batch
    ADD COLUMN IF NOT EXISTS erp_bucket VARCHAR(8) NOT NULL DEFAULT 'UNKNOWN';

COMMENT ON COLUMN tr_batch.erp_bucket IS 'M123 ERP 是否有该批号桶：YES 有 / NO 无（不可分配，可停用）/ UNKNOWN 未校验';
