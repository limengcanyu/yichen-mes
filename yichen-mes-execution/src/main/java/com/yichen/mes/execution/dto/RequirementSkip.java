package com.yichen.mes.execution.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 需求汇总里被跳过/提示的对象：可能是工单（NO_BOM / BOM_ERROR），也可能是自制件（MAKE_NO_ORDER） */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RequirementSkip {

    private Long orderId;

    private String orderDocNo;

    /** MAKE_NO_ORDER 时给出自制件编码 */
    private String materialCode;

    /** NO_BOM / BOM_ERROR / MAKE_NO_ORDER */
    private String reason;

    private String message;
}
