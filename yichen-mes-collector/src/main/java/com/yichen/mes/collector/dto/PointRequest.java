package com.yichen.mes.collector.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 点位新增/修改入参 */
@Data
public class PointRequest {

    private Long channelId;

    private Long collectorDeviceId;

    private String name;

    /** COUNT / SCRAP / STATE */
    private String semantic;

    private String address;

    private String dataType;

    private Boolean littleWord;

    /** DELTA / LEVEL */
    private String counterMode;

    private BigDecimal scaleFactor;

    private BigDecimal valueOffset;

    private BigDecimal pulseQty;

    private String stateMap;

    private String simMode;

    private BigDecimal simValue;

    private String status;
}
