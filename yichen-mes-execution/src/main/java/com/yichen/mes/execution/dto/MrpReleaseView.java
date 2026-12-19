package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 落单批次列表项（页面「落单记录」） */
@Data
public class MrpReleaseView {

    private Long id;

    private String docNo;

    private String status;

    private LocalDate fromDate;

    private LocalDate toDate;

    private Integer makeCount;

    private Integer buyCount;

    private BigDecimal makeQty;

    private BigDecimal buyQty;

    private String workOrderNos;

    private String requisitionNo;

    /** 本次落单的围栏天数（0 = 不限），重试时沿用 */
    private Integer fenceDays;

    private String errorMsg;

    private LocalDateTime createdTime;

    private String remark;
}
