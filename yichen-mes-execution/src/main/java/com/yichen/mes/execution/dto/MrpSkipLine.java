package com.yichen.mes.execution.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 未落单的行及原因（未知库存/在途、缺工艺路线或 BOM、缺需求日） */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MrpSkipLine {

    private Long materialId;

    private String materialCode;

    private String materialName;

    /** MAKE / BUY */
    private String kind;

    /**
     * 原因码（M24-D）：FENCED / MISSING_DUE_DATE / MISSING_ROUTING / MISSING_BOM / UNKNOWN。
     *
     * <p>{@code reason} 是给人看的整句，前端按这个码分组配色（FENCED 用 warning，其余 danger）。
     */
    private String reasonCode;

    private String reason;
}
