package com.yichen.mes.execution.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/** 没有日期的供给：看得见、不参与承诺 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class UndatedSupply {

    /** PURCHASE_IN_TRANSIT / WORK_ORDER */
    private String source;

    private BigDecimal qty;

    private String docNo;
}
