-- V14: 领料红冲（退料）——整单回退，批次回补 + 谱系 RETURN 边 + ERP 反向入库
-- REVERSED 状态在此前版本已预留在状态机注释里，这次真正启用

ALTER TABLE wo_material_issue ADD COLUMN reverse_time TIMESTAMP;
ALTER TABLE wo_material_issue ADD COLUMN reversed_by BIGINT;

COMMENT ON COLUMN wo_material_issue.reverse_time IS '红冲时间';
COMMENT ON COLUMN wo_material_issue.reversed_by IS '红冲操作人';
