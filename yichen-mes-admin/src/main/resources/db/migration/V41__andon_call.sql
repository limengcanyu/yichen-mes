-- M32 安灯呼叫：扩 wo_exception_event（不建第二张表）
-- 见 docs/andon-call-design.md §4

-- 工位级呼叫（换型/首件确认/无在制工单的来料异常）没有工单，放开非空约束
ALTER TABLE wo_exception_event ALTER COLUMN work_order_id DROP NOT NULL;

-- 呼叫来源：AUTO 系统链路（缺料/倒冲/采集停机）/ MANUAL 人工呼叫
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS source VARCHAR(16) DEFAULT 'AUTO';

-- 呼叫来源工位（工单级事件可空；采集停机的设备反查另走 equipment_id）
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS station_id BIGINT;

-- 首次响应：MTTA = responded_at - created_time。关闭时 updated_by 会被覆盖，所以响应人必须独立落列
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS responded_at TIMESTAMP;
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS responded_by BIGINT;

-- 超时升级：ESCALATED 状态的落痕时间（实时是否超时仍按 SLA 现算，两者互补）
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS escalated_at TIMESTAMP;

CREATE INDEX IF NOT EXISTS idx_exception_station ON wo_exception_event (station_id);
CREATE INDEX IF NOT EXISTS idx_exception_status_created ON wo_exception_event (status, created_time);

COMMENT ON COLUMN wo_exception_event.source IS '来源 AUTO/MANUAL';
COMMENT ON COLUMN wo_exception_event.station_id IS '呼叫来源工位';
COMMENT ON COLUMN wo_exception_event.responded_at IS '首次响应时间';
COMMENT ON COLUMN wo_exception_event.responded_by IS '首次响应人';
COMMENT ON COLUMN wo_exception_event.escalated_at IS '超时升级时间';
