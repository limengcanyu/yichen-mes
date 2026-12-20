package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** ATP 子结果：只看库存/在途/在制，不动生产计划 */
@Data
public class AtpDetail {

    private LocalDate promiseDate;

    private BigDecimal onHand;

    /** 无日期供给的合计（看得见、不承诺） */
    private BigDecimal undatedSupplyQty;

    /** 余额曲线的变化点（不是逐日全量） */
    private List<AtpProjectionPoint> projection = new ArrayList<>();
}
