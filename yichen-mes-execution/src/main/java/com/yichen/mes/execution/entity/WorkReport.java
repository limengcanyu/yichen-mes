package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 报工单。状态见 States.WORK_REPORT。
 * 一期简化：报工提交即确认（DRAFT→CONFIRMED 合并为一步，班组长确认流程二期启用）；
 * 已确认报工只能冲销（REVERSED），不可直接修改或删除。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_work_report")
public class WorkReport extends BaseEntity {

    private Long operationTaskId;

    /** 合格数量 */
    private BigDecimal qualifiedQty;

    /** 不合格/报废数量 */
    private BigDecimal scrapQty;

    /** 实际工时（分钟） */
    private Integer workMinutes;

    /** 客户端幂等键（operationTaskId + clientRef 唯一） */
    private String clientRef;

    /** 报工人 */
    private Long reportedBy;

    private LocalDateTime reportedAt;
}
