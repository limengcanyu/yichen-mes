package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/** 生产报废单行（M20）：一行对应一条原领料行 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_material_scrap_line")
public class MaterialScrapLine extends BaseEntity {

    private Long scrapId;

    private Integer lineNo;

    /** 原领料行主键 */
    private Long issueLineId;

    private Long materialId;

    private String materialCode;

    private Long batchId;

    private String batchNo;

    /** M67：本次报废的号（逗号分隔），同一张单内一个号只能出现一次 */
    private String serialNos;

    private BigDecimal qty;

    /** 报废原因码（ScrapReasons），落库只存码 */
    private String scrapReason;

    /** 中文名不落库，读取时按 ScrapReasons 映射 */
    @TableField(exist = false)
    private String scrapReasonLabel;
}
