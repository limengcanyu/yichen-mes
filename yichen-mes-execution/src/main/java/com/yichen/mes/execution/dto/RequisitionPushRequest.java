package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.List;

/** 生成请购单入参：筛选条件与页面需求汇总一致，pushNo 有值表示重试同一批次 */
@Data
public class RequisitionPushRequest {

    private List<String> statuses;

    private String from;

    private String to;

    private Boolean onlyShortage;

    /** 可空；传已有失败批次号即重试，传已成功批次号直接回原结果 */
    private String pushNo;

    private String remark;
}
