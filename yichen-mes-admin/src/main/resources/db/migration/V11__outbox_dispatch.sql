-- V11: Outbox 投递诊断字段
-- 背景：M7 ERP 回写由 Outbox 投递器轮询消费，需要记录失败原因与退避时间，
--      否则故障期无法判断「为什么没推过去」，且会持续打爆 ERP。
ALTER TABLE sys_outbox ADD COLUMN IF NOT EXISTS last_error VARCHAR(500);
ALTER TABLE sys_outbox ADD COLUMN IF NOT EXISTS next_retry_at TIMESTAMP;

COMMENT ON COLUMN sys_outbox.last_error IS '最近一次投递结果说明 / 失败原因（截断 500 字）';
COMMENT ON COLUMN sys_outbox.next_retry_at IS '指数退避：下次允许投递时间，为空表示立即可投';

CREATE INDEX IF NOT EXISTS idx_outbox_retry ON sys_outbox (send_status, next_retry_at);
