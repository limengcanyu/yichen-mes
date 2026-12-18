package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.entity.SchedulePlan;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface SchedulePlanMapper extends BaseMapper<SchedulePlan> {

    /** 当日最大单号（不走 Mapper 默认过滤，避免逻辑删除后重号撞唯一索引） */
    @Select("SELECT max(doc_no) FROM wo_schedule_plan WHERE doc_no LIKE #{prefix} || '%'")
    String selectMaxDocNo(@Param("prefix") String prefix);
}
