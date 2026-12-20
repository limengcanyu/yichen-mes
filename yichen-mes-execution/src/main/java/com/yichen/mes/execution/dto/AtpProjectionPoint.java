package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;

/** 余额曲线的一个变化点 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AtpProjectionPoint {

    private LocalDate date;

    /** 当天新增供给 */
    private BigDecimal supply;

    /** 当天新增需求 */
    private BigDecimal demand;

    /** 累计余额（已扣本次承诺量） */
    private BigDecimal balance;
}
