-- M34 收尾：OPC-UA 没有从站号，服务层按协议置 unit_id = NULL，
-- 但 V42 给这一列带了 DEFAULT 1，插入时 NULL 被默认值悄悄覆盖成 1（真机验收抓到）。
-- 去掉默认值：Modbus/SIM 由服务层显式写 1，OPC-UA 才真正存 NULL。
ALTER TABLE dev_channel ALTER COLUMN unit_id DROP DEFAULT;
