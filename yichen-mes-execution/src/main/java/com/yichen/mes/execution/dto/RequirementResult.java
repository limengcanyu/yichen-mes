package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 跨工单净需求汇总结果（对标 SAP MD04 的清单头 + 行） */
@Data
public class RequirementResult {

    /** 纳入需求池的工单数 */
    private Integer orderCount = 0;

    private Integer lineCount = 0;

    /** 净需求 > 0 的行数 */
    private Integer shortageCount = 0;

    /** 结存未知的行数 */
    private Integer unknownCount = 0;

    /** 在途查询失败的行数（这些行不会被推成请购单） */
    private Integer inTransitUnknownCount = 0;

    /** 建议采购金额合计（无采购价的行不计入） */
    private BigDecimal amountTotal = BigDecimal.ZERO;

    private List<RequirementLine> lines = new ArrayList<>();

    /** 没算进需求的工单（无 BOM / BOM 归档 / 展开失败），页面提示用 */
    private List<RequirementSkip> skipped = new ArrayList<>();
}
