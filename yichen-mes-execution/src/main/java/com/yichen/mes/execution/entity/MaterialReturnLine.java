package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableField;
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

    /** M67：本次退/冲的号（逗号分隔），必须是该领料行已领且未退未废的号 */
    private String serialNos;

    /** 退料数量 */
    private BigDecimal qty;

    /** 退料原因（M19）：MATERIAL_DEFECT / PROCESS_CHANGE / OVER_ISSUE / OTHER，见 {@link ReturnReasons} */
    private String returnReason;

    /** 原因中文名（不落库，仅展示用） */
    @TableField(exist = false)
    private String returnReasonLabel;
}
