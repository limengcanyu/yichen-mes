package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 工单已申报的序列号（M66，工单详情展示用） */
@Data
public class WorkOrderSerialView {

    private String serialNo;

    private LocalDateTime reportedAt;
}
