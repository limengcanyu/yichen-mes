package com.yichen.mes.collector.dto;

import lombok.Data;

/** 设备接入配置（新建/修改） */
@Data
public class CollectorDeviceRequest {

    private String name;

    private Long equipmentId;

    private Long stationId;

    private Integer batchSize;

    private Integer flushSeconds;

    /** ENABLED / DISABLED */
    private String status;

    private String remark;
}
