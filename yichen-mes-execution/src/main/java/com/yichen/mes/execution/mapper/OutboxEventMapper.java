package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.entity.OutboxEvent;
import org.apache.ibatis.annotations.Mapper;

/** OutboxEvent Mapper */
@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {
}
