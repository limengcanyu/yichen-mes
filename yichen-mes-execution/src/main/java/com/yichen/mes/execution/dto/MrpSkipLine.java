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

    private String reason;
}
