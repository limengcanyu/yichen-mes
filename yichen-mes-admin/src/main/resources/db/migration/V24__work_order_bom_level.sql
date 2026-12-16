ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS parent_order_id BIGINT;
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS root_order_id   BIGINT;
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS bom_level       INT DEFAULT 0;

COMMENT ON COLUMN wo_order.parent_order_id IS '父工单 id：BOM 展开生成时写入，手工建单为空';
COMMENT ON COLUMN wo_order.root_order_id   IS '根工单 id：顶层工单=自身 id，子工单继承父的根';
COMMENT ON COLUMN wo_order.bom_level       IS 'BOM 层级：顶层 0，子工单 1，孙工单 2';

CREATE INDEX IF NOT EXISTS idx_wo_parent ON wo_order (tenant_id, parent_order_id);
