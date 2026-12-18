-- M23-APS1 补丁：把老工单「只填了计划完工」的意图固化成交期。
--
-- 背景：APS 应用方案会回写 wo_order.plan_start_time / plan_end_time（计划完工）。
-- 若排程把 plan_end_time 当交期用，第二次排程就会拿自己的上次结果排序，
-- 「是否延期」永远按期（自我参照）。交期必须落在不会被排程改写的 due_time 上。
-- 新数据由 WorkOrderService.create 固化，历史数据在这里回填一次。

UPDATE wo_order
   SET due_time = plan_end_time
 WHERE due_time IS NULL
   AND plan_end_time IS NOT NULL
   AND deleted = FALSE;
