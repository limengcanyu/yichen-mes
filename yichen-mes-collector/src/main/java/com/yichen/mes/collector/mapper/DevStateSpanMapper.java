package com.yichen.mes.collector.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.collector.dto.SpanRow;
import com.yichen.mes.collector.entity.DevStateSpan;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface DevStateSpanMapper extends BaseMapper<DevStateSpan> {

    /** 未分类的停机区间（M35）：窗口内按开始时间倒序 */
    @Select("""
            SELECT s.id, s.equipment_id, e.code AS equipment_code, e.name AS equipment_name,
                   s.start_time, s.end_time
            FROM dev_state_span s
            LEFT JOIN base_equipment e ON e.id = s.equipment_id AND e.deleted = FALSE
            WHERE s.deleted = FALSE AND s.state = 'DOWN' AND s.reason_code IS NULL
              AND s.start_time < #{to}
              AND (s.end_time IS NULL OR s.end_time > #{from})
            ORDER BY s.start_time DESC
            LIMIT #{limit}
            """)
    List<SpanRow> selectUnclassified(@Param("from") LocalDateTime from,
                                     @Param("to") LocalDateTime to,
                                     @Param("limit") int limit);

    /** 被引用次数：被区间用过的主数据只能停用，不能删除 */
    @Select("SELECT COUNT(1) FROM dev_state_span s WHERE s.deleted = FALSE AND s.reason_code = #{code}")
    long countByReasonCode(@Param("code") String code);
}
