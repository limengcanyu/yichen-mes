package com.yichen.mes.execution.dto;

import lombok.Data;

/**
 * 无法落到资源组的需求（工序没有工位类型、该类型没有可用工位、或一年都装不下）。
 *
 * <p>这些分钟必须在页面点名：静默丢弃会让主表看起来还有余量，是最危险的一种错。
 */
@Data
public class RcpUnassigned {

    /** 来源：DEMAND（MRP 净需求）/ ORDER（已落单未排程工单） */
    private String source;

    /** 需求单号 / 工单号（A 源取来源订单号的首个，没有则空） */
    private String docNo;

    /** 物料编码（本地镜像查得到才有） */
    private String materialCode;

    private Integer operationSeq;

    private String operationName;

    /** NO_STATION_TYPE / NO_AVAILABLE_STATION / NO_CAPACITY */
    private String reason;

    private Long minutes;

    /** 原因说明（给人看的一句） */
    public String getReasonText() {
        return switch (reason == null ? "" : reason) {
            case "NO_STATION_TYPE" -> "工序未填工位类型";
            case "NO_AVAILABLE_STATION" -> "该工位类型没有可用工位";
            case "NO_CAPACITY" -> "找不到可排的工作日（日历或产能异常）";
            default -> reason;
        };
    }
}
