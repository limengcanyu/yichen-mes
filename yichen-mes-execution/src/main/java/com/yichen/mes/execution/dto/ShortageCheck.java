package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 工单齐套检查结果 */
@Data
public class ShortageCheck {

    private Long workOrderId;

    private String bomCode;

    private String bomVersion;

    /** true = 可以下达（无缺料行；未配 BOM 也算 true） */
    private Boolean ready;

    /** 结存未知的行数：不拦下达，但要在页面提示"库存未知" */
    private Integer unknownCount = 0;

    /** 未配 BOM / BOM 已归档时的提示语 */
    private String message;

    private List<ShortageLine> lines = new ArrayList<>();
}
