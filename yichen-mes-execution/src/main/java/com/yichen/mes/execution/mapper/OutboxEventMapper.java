package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.dto.OutboxStatusCount;
import com.yichen.mes.execution.entity.OutboxEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** OutboxEvent Mapper */
@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {

    /**
     * 按主题 × 投递状态聚合（M110 汇总用）。
     *
     * <p>在 SQL 里聚合而不是把全表拉回 Java 里数：outbox 是只增不减的表
     * （成功事件不会自动清理），行数会随业务线性增长。
     */
    @Select("""
            SELECT topic,
                   send_status AS sendStatus,
                   COUNT(1) AS cnt,
                   MIN(CASE WHEN send_status = 'DEAD' THEN created_time END) AS earliestDeadTime
            FROM sys_outbox
            WHERE deleted = FALSE
            GROUP BY topic, send_status
            """)
    List<OutboxStatusCount> selectStatusCounts();
}
