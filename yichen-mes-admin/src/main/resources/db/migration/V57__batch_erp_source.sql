-- M112：ERP 批次按需镜像（docs/erp-batch-mirror-design.md §3.2）
--
-- 1) 加三列：来源（MANUAL 手工 / ERP 镜像）、仓库、上次同步时刻。
--    历史行默认 MANUAL —— 它们本来就是 MES 自己造出来的批号，语义正确，不做数据迁移。
-- 2) 唯一键从「批号全局唯一」改成「物料内批号唯一」。
--    新语义与 ERP uk_base_batch(tenant_id, material_id, batch_no) 对齐：同一个批号字符串
--    在不同物料下是两回事（ERP 的 C-<materialId>-... 天然含物料，MES 侧的 B-01 这类短批号则未必）。
--    当前 batch_no 全局唯一 ⇒ 三列组合必然唯一，加索引不会因重复数据失败。
-- 3) warehouse_id 只作留痕，不进唯一键：MES 只对接单仓，跨仓同一批号建两行没有业务意义。
--
-- 旧约束的删除写成 DO 块按「列集合恰好是 (batch_no) 的 UNIQUE 约束/索引」动态匹配：
-- V6 写的是列级 `batch_no VARCHAR(64) UNIQUE`，PG 自动命名通常是 tr_batch_batch_no_key，
-- 但依赖名字的 DROP 一旦不匹配就会静默失败（约束还在，插入第二物料的同批号直接撞键），
-- 这类「迁移报 success 但没生效」的坑在本仓已经踩过。

ALTER TABLE tr_batch ADD COLUMN IF NOT EXISTS source VARCHAR(16) NOT NULL DEFAULT 'MANUAL';
ALTER TABLE tr_batch ADD COLUMN IF NOT EXISTS warehouse_id BIGINT;
ALTER TABLE tr_batch ADD COLUMN IF NOT EXISTS erp_synced_time TIMESTAMP;

COMMENT ON COLUMN tr_batch.source IS '批次来源：MANUAL 手工建档 / ERP 从 ERP 库存桶镜像（M112）';
COMMENT ON COLUMN tr_batch.warehouse_id IS 'ERP 仓库 ID，仅 ERP 镜像批次有值（留痕用，不进唯一键）';
COMMENT ON COLUMN tr_batch.erp_synced_time IS '上次从 ERP 同步可用量的时刻；手工批次为空';

-- 删掉所有「批号维度」的唯一键（不管它叫什么、是约束还是索引）。
-- 实测 V6 之后 V9 把列级 UNIQUE 换成了 (tenant_id, batch_no) 的独立唯一索引 uk_tr_batch_no，
-- 只按名字或只按「单列索引」匹配都会漏，所以两条路都走：
--   a) 显式点名已知的两种历史形态；b) 动态兜底任何「唯一索引列里含 batch_no 但不含 material_id」的索引。
ALTER TABLE tr_batch DROP CONSTRAINT IF EXISTS tr_batch_batch_no_key;
DROP INDEX IF EXISTS uk_tr_batch_batch_no;
DROP INDEX IF EXISTS uk_tr_batch_no;

DO $$
DECLARE
    i RECORD;
BEGIN
    FOR i IN SELECT indexname FROM pg_indexes
             WHERE schemaname = current_schema() AND tablename = 'tr_batch'
               AND indexdef LIKE 'CREATE UNIQUE INDEX%'
               AND indexdef LIKE '%batch_no%'
               AND indexdef NOT LIKE '%material_id%'
    LOOP
        EXECUTE format('DROP INDEX IF EXISTS %I', i.indexname);
    END LOOP;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS uk_tr_batch_material_no
    ON tr_batch (tenant_id, material_id, batch_no) WHERE deleted = FALSE;

CREATE INDEX IF NOT EXISTS idx_tr_batch_material_source
    ON tr_batch (material_id, source);
