package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.entity.SchedulePlanItem;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface SchedulePlanItemMapper extends BaseMapper<SchedulePlanItem> {

    /** 某工单某工序最近一次已应用的排程（下达时回填任务计划时间用） */
    @Select("SELECT i.* FROM wo_schedule_plan_item i"
            + " JOIN wo_schedule_plan p ON p.id = i.plan_id"
            + " WHERE i.work_order_id = #{workOrderId} AND i.seq = #{seq}"
            + " AND i.deleted = FALSE AND p.deleted = FALSE"
            + " AND p.plan_status = 'APPLIED' AND i.item_status = 'SCHEDULED'"
            + " ORDER BY p.created_time DESC, p.id DESC LIMIT 1")
    SchedulePlanItem selectAppliedItem(@Param("workOrderId") Long workOrderId, @Param("seq") Integer seq);
}
