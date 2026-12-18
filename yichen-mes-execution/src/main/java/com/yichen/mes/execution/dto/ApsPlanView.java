package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/** 排程方案（头 + 明细 + 工单汇总） */
@Data
public class ApsPlanView {
    private Long planId;
    private String docNo;
    private String planStatus;
    private String direction;
    private LocalDateTime anchorTime;
    private Integer orderCount;
    private Integer itemCount;
    private List<ApsItemView> items;
    private List<ApsOrderView> orders;
}
