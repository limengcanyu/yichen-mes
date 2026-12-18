package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.dto.LaborCostRow;
import com.yichen.mes.execution.entity.WorkReport;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;

/** WorkReport Mapper */
@Mapper
public interface WorkReportMapper extends BaseMapper<WorkReport> {

    /**
     * 工单人工成本聚合（M22-C-1）：一次查询同时给出工时、金额与两类提示计数。
     *
     * <p>口径：只算 {@code CONFIRMED} 报工（报工冲销 REVERSED 目前未实现，条件先写死，将来上线不必回头改），
     * 费率取 {@code COALESCE(工序 labor_rate, 全局默认)}；两处都是 0 的工时不产生人工，
     * 但单独计进 {@code unrated_minutes}，让前端能解释「这段时间为什么没算成钱」。
     */
    @Select("SELECT COALESCE(SUM(COALESCE(r.work_minutes, 0)), 0) AS minutes, " +
            "COALESCE(SUM(COALESCE(r.work_minutes, 0) / 60.0 * " +
            "           COALESCE(o.labor_rate, CAST(#{defaultRate} AS NUMERIC))), 0) AS amount, " +
            "COALESCE(SUM(CASE WHEN COALESCE(r.work_minutes, 0) = 0 THEN 1 ELSE 0 END), 0) AS missing_count, " +
            "COALESCE(SUM(CASE WHEN COALESCE(r.work_minutes, 0) > 0 " +
            "                  AND COALESCE(o.labor_rate, CAST(#{defaultRate} AS NUMERIC)) = 0 " +
            "             THEN r.work_minutes ELSE 0 END), 0) AS unrated_minutes " +
            "FROM wo_work_report r " +
            "JOIN wo_operation_task t ON t.id = r.operation_task_id " +
            "LEFT JOIN base_operation o ON o.id = t.operation_id " +
            "WHERE t.work_order_id = #{workOrderId} AND r.status = 'CONFIRMED' " +
            "AND COALESCE(r.deleted, false) = false AND COALESCE(t.deleted, false) = false")
    LaborCostRow aggregateLabor(@Param("workOrderId") Long workOrderId,
                                @Param("defaultRate") BigDecimal defaultRate);
}
