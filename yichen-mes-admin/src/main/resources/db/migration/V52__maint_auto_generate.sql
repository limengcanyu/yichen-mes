-- M42 保养计划自动生成任务（时间基调度）
-- 设计见 docs/maint-auto-generate-design.md：
-- 自动生成是「计划级属性」，与 advance_days（页面预警标色）语义分开；
-- 判定口径唯一出处 MaintDues.nextDue，定时任务与手动按钮走同一条代码路径。

ALTER TABLE base_maint_plan
  ADD COLUMN auto_generate BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN generate_ahead_days INTEGER NOT NULL DEFAULT 0;

-- 提前生成天数不能超过一个周期：超过就会出现「上一期还在途又开下一期」
ALTER TABLE base_maint_plan
  ADD CONSTRAINT ck_maint_plan_generate_ahead
  CHECK (generate_ahead_days >= 0 AND generate_ahead_days <= cycle_days);

COMMENT ON COLUMN base_maint_plan.auto_generate IS '是否参与到期自动生成任务（默认关：存量计划升级后行为不变）';
COMMENT ON COLUMN base_maint_plan.generate_ahead_days IS '提前多少天自动生成任务，0=到期当天；与 advance_days（页面「即将到期」标色）语义不同';
