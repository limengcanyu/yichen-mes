package com.yichen.mes.collector.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 点位列表行：带设备编码/名称，避免前端再查一次 */
@Data
public class PointView {

    private Long id;
    private Long channelId;
    private Long collectorDeviceId;
    private String equipmentCode;
    private String equipmentName;
    private String name;
    private String semantic;
    private String address;
    private String dataType;
    private Boolean littleWord;
    private String counterMode;
    private BigDecimal scaleFactor;
    private BigDecimal valueOffset;
    private BigDecimal pulseQty;
    private String stateMap;
    private BigDecimal lastValue;
    private String lastStableState;
    private String simMode;
    private BigDecimal simValue;
    private String lastError;
    private LocalDateTime lastErrorAt;
    private String status;
}
