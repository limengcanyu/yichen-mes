-- M23-APS3C：工序归属车间（资源池）。空 = 不限车间，沿用全厂按类型挑工位。
ALTER TABLE base_operation ADD COLUMN workshop_id BIGINT;

COMMENT ON COLUMN base_operation.workshop_id IS '归属车间（APS 资源池）：空 = 不限；非空时排程只在该车间的可用工位里挑';

CREATE INDEX IF NOT EXISTS idx_operation_workshop ON base_operation (workshop_id);
