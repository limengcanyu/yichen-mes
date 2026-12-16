package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/** 退料单行：指向原领料行，按数量退 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_material_return_line")
public class MaterialReturnLine extends BaseEntity {

    private Long returnId;

    private Integer lineNo;

    /** 原领料行主键 */
    private Long issueLineId;

    private Long materialId;

    private String materialCode;

    private Long batchId;

    private String batchNo;

    /** 退料数量 */
    private BigDecimal qty;
}
