package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 工序任务：工单 × 工序的运行时实例，工单下达时按工艺路线展开生成。
 * 状态见 States.OPERATION_TASK。派工信息直接落在本表（一期不建独立派工流水表）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_operation_task")
public class OperationTask extends BaseEntity {

    private Long workOrderId;

    /** 引用工序定义（base_operation.id） */
    private Long operationId;

    /** 工序序号（冗余，便于排序与顺序守卫） */
    private Integer seq;

    /** 派工人员 */
    private Long assigneeId;

    /** 派工工位 */
    private Long stationId;

    /** 派工设备 */
    private Long equipmentId;

    /** 计划数量（下达时 = 工单计划数量） */
    private BigDecimal planQty;

    /** 累计合格数（报工汇总） */
    private BigDecimal qualifiedQty;

    /** 累计报废数（报工汇总） */
    private BigDecimal scrapQty;

    /** 排程计划开始（下达时从已应用的排程方案带出，可被人工覆盖） */
    private LocalDateTime planStartTime;
    /** 排程计划结束 */
    private LocalDateTime planEndTime;

    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;

    /** 下达快照：本工序是否委外（M118，之后改工序主数据不影响在制工单） */
    private Boolean isOutsourced = Boolean.FALSE;
    /** 下达快照：外协供应商 id */
    private Long subcontractSupplierId;
    /** 下达快照：外协供应商名称 */
    private String subcontractSupplierName;
    /** 下达快照：加工费单价（元/件，不含税） */
    private BigDecimal subcontractPrice = BigDecimal.ZERO;
    /** 下达快照：外协提前期（天） */
    private Integer subcontractLeadDays = 0;
}
