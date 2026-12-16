-- M8-D 倒冲差异补领：缺料只扣到能扣的量，库存到位后按同一工单补扣，累计不超 BOM 总需求
ALTER TABLE wo_backflush ADD COLUMN IF NOT EXISTS supplemented_qty DECIMAL(18,4) DEFAULT 0;
ALTER TABLE wo_backflush ADD COLUMN IF NOT EXISTS last_supplement_time TIMESTAMP;
