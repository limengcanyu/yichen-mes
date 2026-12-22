-- M34 OPC-UA 适配：NodeId 比 Modbus 寄存器地址长（ns=2;s=Plant1.Line2.Device3.TagName 常见 40~80 字符），
-- 64 位装不下；唯一索引 uk_dev_point_addr 依赖该列，改类型会自动重建。
ALTER TABLE dev_point ALTER COLUMN address TYPE VARCHAR(255);

COMMENT ON COLUMN dev_point.address IS 'MODBUS_TCP：COIL:5 / DISCRETE:2 / HOLDING:100 / INPUT:0（0 基址）；OPC_UA：NodeId（ns=2;s=Tag 或 ns=2;i=1001，大小写敏感）';
