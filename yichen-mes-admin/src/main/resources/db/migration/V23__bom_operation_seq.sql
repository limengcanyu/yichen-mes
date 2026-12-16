-- M10-A 组件投入工序：BOM 行绑定工艺路线工序（对标 SAP BOM item 工序分配 / Oracle WIP operation_seq_num）
-- 空值 = 末工序投入（兼容一期「末工序一次扣完」的口径）
-- 设计见 docs/bom-operation-backflush-design.md

ALTER TABLE base_bom_line ADD COLUMN IF NOT EXISTS operation_seq INT;
COMMENT ON COLUMN base_bom_line.operation_seq IS
    '组件投入工序序号（base_operation.seq）；空 = 末工序。仅当 BOM 引用了工艺路线时可填';
