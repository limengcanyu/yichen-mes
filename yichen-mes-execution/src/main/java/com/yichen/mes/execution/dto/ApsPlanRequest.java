package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/** 生成排程方案的请求 */
@Data
public class ApsPlanRequest {

    /** 参与排程的工单（只排 CREATED / SCHEDULED 的，其余标 SKIPPED） */
    private List<Long> workOrderIds;

    /** 基准时间，空 = 当前时间 */
    private LocalDateTime anchorTime;

    /** FORWARD（默认）/ BACKWARD；非法值按 FORWARD */
    private String direction;

    private String remark;
}
