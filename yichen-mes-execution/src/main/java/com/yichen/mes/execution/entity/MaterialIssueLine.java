package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/** 领料发料单行：一行一个物料；batch_id 为空表示该物料不做批次管理 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_material_issue_line")
public class MaterialIssueLine extends BaseEntity {

    private Long issueId;

    /** 行号，单内从 1 递增；同时作为 ERP 幂等键后缀 */
    private Integer lineNo;

    private Long materialId;

    private String materialCode;

    /** 需求量（手工填，BOM 落地后由 BOM 带出） */
    private BigDecimal requiredQty;

    /** 实发量，必须 > 0 */
    private BigDecimal issueQty;

    /** 累计已退数量：与已报废共用可处理池 = issueQty − returnedQty − scrappedQty */
    private BigDecimal returnedQty;

    /** 累计已报废数量（M20）：料废/损坏，不回可用库存 */
    private BigDecimal scrappedQty;

    private Long batchId;

    private String batchNo;

    /** 可空：领料归属到具体工序任务 */
    private Long operationTaskId;
}
