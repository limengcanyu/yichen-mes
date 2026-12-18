package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 排程方案头（APS 一期）。预览先落 PREVIEW，确认后 APPLIED，被同批新方案取代后 SUPERSEDED。
 * 业务状态用 plan_status —— BaseEntity 的 status 列照建但不使用。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_schedule_plan")
public class SchedulePlan extends BaseEntity {

    /** 排程基准时间：所有工序不早于它 */
    private LocalDateTime anchorTime;

    /** PREVIEW / APPLIED / SUPERSEDED */
    private String planStatus;

    /** FORWARD = 正排（从基准往后，给最早完工）/ BACKWARD = 倒排（从交期往前，给最晚开工） */
    private String direction;

    private Integer orderCount;
    private Integer itemCount;
}
