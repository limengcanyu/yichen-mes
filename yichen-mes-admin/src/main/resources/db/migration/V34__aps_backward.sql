-- ============================================
-- V34: 规则排程（APS 二期）——倒排与交期可行性
-- 设计见 docs/aps-backward-scheduling-design.md
-- ============================================

-- 排程方向：FORWARD 正排（从基准往后排，回答「最早何时完工」）、
-- BACKWARD 倒排（从交期往前排，回答「最晚何时必须开工」）。
-- 历史方案全部是正排，默认值即正确回填。
ALTER TABLE wo_schedule_plan ADD COLUMN direction VARCHAR(16) NOT NULL DEFAULT 'FORWARD';
COMMENT ON COLUMN wo_schedule_plan.direction IS '排程方向：FORWARD 正排 / BACKWARD 倒排';

-- 三个分析列落在该工单的每一行（同值），避免「哪一行才有值」的约定成本：
-- earliest_end = 无限产能理论最早完工（只排这一张单、不占他人工位）
-- latest_start = 倒排最晚开工（无交期为空）
-- feasibility  = FEASIBLE / SCHEDULE_LATE（本次方案排不进交期）/ CAPACITY_LATE（产能本身不够）
ALTER TABLE wo_schedule_plan_item ADD COLUMN earliest_end TIMESTAMP;
ALTER TABLE wo_schedule_plan_item ADD COLUMN latest_start TIMESTAMP;
ALTER TABLE wo_schedule_plan_item ADD COLUMN feasibility VARCHAR(16);
COMMENT ON COLUMN wo_schedule_plan_item.earliest_end IS '无限产能理论最早完工（交期可行性判定基线）';
COMMENT ON COLUMN wo_schedule_plan_item.latest_start IS '倒排最晚开工时间（无交期为空）';
COMMENT ON COLUMN wo_schedule_plan_item.feasibility IS '交期可行性：FEASIBLE / SCHEDULE_LATE / CAPACITY_LATE';
