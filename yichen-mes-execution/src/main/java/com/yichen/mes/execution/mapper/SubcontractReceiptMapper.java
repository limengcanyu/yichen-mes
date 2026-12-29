package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.entity.SubcontractReceipt;
import org.apache.ibatis.annotations.Mapper;

/** M120 委外收货台账（只 insert/select，无删除路径） */
@Mapper
public interface SubcontractReceiptMapper extends BaseMapper<SubcontractReceipt> {
}
