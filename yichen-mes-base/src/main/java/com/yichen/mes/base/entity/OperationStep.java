package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 作业步骤
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_operation_step")
public class OperationStep extends BaseEntity {
    private Long operationId;
    private Integer seq;
    private String instruction;
    private Boolean isScanRequired;
    /** 工艺参数规格（JSON，二期采集用） */
    private String paramSpec;
}
