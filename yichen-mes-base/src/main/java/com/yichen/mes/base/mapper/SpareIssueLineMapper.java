package com.yichen.mes.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.base.dto.MaintTaskSpareCost;
import com.yichen.mes.base.entity.SpareIssueLine;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

@Mapper
public interface SpareIssueLineMapper extends BaseMapper<SpareIssueLine> {

    /**
     * 按保养任务汇总备件成本：<b>只算已出库行</b>（{@code issued = TRUE}）。
     *
     * <p>草稿是「还没出库的意向」，算进成本会让账对不上（设计 Q8）。
     */
    @Select("""
            <script>
            SELECT i.maint_task_id AS taskId, COALESCE(SUM(l.cost_amount), 0) AS amount
            FROM base_spare_issue_line l
            JOIN base_spare_issue i ON i.id = l.issue_id
            WHERE l.deleted = FALSE AND i.deleted = FALSE AND l.issued = TRUE
              AND i.maint_task_id IN
              <foreach collection="taskIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY i.maint_task_id
            </script>
            """)
    List<MaintTaskSpareCost> sumCostByTaskIds(@Param("taskIds") Collection<Long> taskIds);
}
